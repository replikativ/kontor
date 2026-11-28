(ns kontor.custody.billing
  "From custody to an invoice (ADR-173 §4.6): event → billable activity →
   rate → charge → human-confirmed invoice. The warehouse's books see
   custody only here, as revenue.

   1. Capture. Handling activities are written by the custody writer in the
      event's own transaction (`kontor.custody.capture`); storage by
      `record-storage!`, one row per depositor × unit × basis × day,
      measured as of the day's end. Both ids are deterministic, so both are
      idempotent; re-measuring a day after a late fact corrects it.
   2. Rating. `rate!` prices activities against the rate card (house rates,
      overridden per depositor, versioned by valid time; free days per unit
      from its arrival). Pure and re-runnable: a charge already on an
      invoice is never edited — a different result is reported as a delta
      for a credit or debit memo.
   3. Invoice. `draft-invoice!` turns a depositor's unbilled charges for a
      period into a kontor draft invoice and links every charge to its
      line. A person sends it (`kontor.document.invoice/send!` with the
      country's posting builder).
   4. Leakage. `leakage` lists what fell through: activities with no
      charge, charges on no invoice, billable events with no activity,
      stored days with no storage row, and voided activities that were
      already invoiced.
   5. Accrual. `accrue-unbilled!` books rated-but-unbilled revenue at the
      period's end through kontor.metering (Dr unbilled receivables /
      Cr warehousing income), reversed on the next period's first day.

   Missing master data never bills zero: an activity without a rate is
   reported, not charged."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [kontor.custody.capture :as capture]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.status :as status]
            [kontor.document.invoice :as invoice]
            [kontor.metering :as metering]
            [kontor.money :as m]
            [kontor.validation :as validation])
  (:import [java.math RoundingMode]
           [java.time Instant ZoneOffset]
           [java.util Date]))

(def ^:private day-ms 86400000)

(defn day-start
  "The UTC day containing `t`, as the Date of its first instant."
  ^Date [^Date t]
  (Date. (* day-ms (Math/floorDiv (.getTime t) (long day-ms)))))

(defn- day-label [^Date day]
  (str (.toLocalDate (.atOffset (Instant/ofEpochMilli (.getTime day)) ZoneOffset/UTC))))

(defn- refuse [type msg data]
  (throw (ex-info (str "[" type "] " msg) (assoc data :type type))))

;; ============================================================================
;; Master data: capture rules and the rate card
;; ============================================================================

(defn define-rule!
  "`{:step :receiving :basis :handling/carton-in :measure :pieces-in}`; for
   storage, `:step :storage-day` with a measure from
   `capture/storage-measures`. `:facility` limits it to one facility."
  [conn {:keys [step basis measure facility]}]
  (when-not (if (= :storage-day step)
              (capture/storage-measures measure)
              (capture/measures measure))
    (refuse ::unknown-measure "Unknown measure for this step" {:step step :measure measure}))
  (d/transact conn [(cond-> {:kontor.custody.rule/id (str (symbol step) "|" (symbol basis)
                                                         (when facility (str "|" facility)))
                             :kontor.custody.rule/step step
                             :kontor.custody.rule/basis basis
                             :kontor.custody.rule/measure measure}
                      facility (assoc :kontor.custody.rule/facility facility))]))

(defn define-rate!
  "A rate from `:valid-from` on; `:depositor` absent for the house rate."
  [conn {:keys [depositor basis price valid-from free-days]}]
  (d/transact conn [(cond-> {:kontor.custody.rate/id (str (or depositor "*") "|" (symbol basis) "|"
                                                         (.getTime ^Date valid-from))
                             :kontor.custody.rate/basis basis
                             :kontor.custody.rate/price (bigdec price)
                             :kontor.custody.rate/valid-from valid-from}
                      depositor (assoc :kontor.custody.rate/depositor
                                       [:kontor.partner/external-id depositor])
                      free-days (assoc :kontor.custody.rate/free-days (long free-days)))]))

(defn rate-for
  "The rate entity for a depositor's activity on `day`: the depositor's own
   rate if one is in force, else the house rate; the latest in force wins."
  [db dep-eid basis ^Date day]
  (->> (d/q '[:find ?r ?from ?dep
              :in $ ?basis
              :where
              [?r :kontor.custody.rate/basis ?basis]
              [?r :kontor.custody.rate/valid-from ?from]
              [(get-else $ ?r :kontor.custody.rate/depositor :house) ?dep]]
            db basis)
       (filter (fn [[_ ^Date from dep]] (and (not (.after from day)) (or (= dep dep-eid) (= dep :house)))))
       (sort-by (fn [[_ ^Date from dep]] [(if (= dep :house) 0 1) (.getTime from)]))
       last
       first))

;; ============================================================================
;; Storage: one row per depositor × unit × basis × day
;; ============================================================================

(defn- storage-rows
  "The storage activities `day` should have, as of its end."
  [db ^Date day]
  (let [day (day-start day)
        end (Date. (+ (.getTime day) (dec day-ms)))
        rules (capture/rules db :storage-day)
        stock (ledger/on-hand db {:as-of-valid end :group-by [:depositor :unit :hu :location]})
        per-unit (group-by (juxt :depositor :unit) (keys stock))]
    (when (seq rules)
      (for [[[dep unit] all-ks] per-unit
            [basis measure fac] rules
            :let [ks (if (= :any fac) all-ks (filter #(= fac (first (:location %))) all-ks))]
            :when (seq ks)
            :let [q (case measure
                      :pieces (reduce + 0M (map stock ks))
                      :hus (bigdec (count (distinct (keep :hu ks))))
                      :units 1M)]
            :when (pos? q)]
        {:kontor.custody.activity/id (str dep "|" (symbol basis) "|" (day-label day) "|" unit)
         :kontor.custody.activity/depositor [:kontor.partner/external-id dep]
         :kontor.custody.activity/unit [:kontor.custody.unit/id unit]
         :kontor.custody.activity/basis basis
         :kontor.custody.activity/qty q
         :kontor.custody.activity/day day}))))

(defn- storage-activities-on
  "[[eid id] …] of the storage activities measured for `day` (rows with no
   source event)."
  [db ^Date day]
  (d/q '[:find ?a ?id
         :in $ ?day
         :where
         [?a :kontor.custody.activity/day ?day]
         [?a :kontor.custody.activity/id ?id]
         (not [?a :kontor.custody.activity/event _])]
       db day))

(defn record-storage!
  "Measure storage for `day`. Idempotent; re-running after a late fact
   corrects the day (a unit whose stock has gone is set to zero). Refused
   for a day in a closed billing period."
  [conn ^Date day]
  (let [db (d/db conn)
        day (day-start day)]
    (when-let [p (ledger/closed-period-at db day)]
      (refuse ::period-closed (str "Billing period " p " is closed") {:period p :day day}))
    (let [rows (storage-rows db day)
          ids (set (map :kontor.custody.activity/id rows))
          gone (for [[a id] (storage-activities-on db day) :when (not (ids id))]
                 {:db/id a :kontor.custody.activity/qty 0M})]
      (d/transact conn (into (vec rows) gone)))))

;; ============================================================================
;; Rating
;; ============================================================================

(defn- activities-in
  "Activity eids whose day is in `[from, to)`."
  [db ^Date from ^Date to]
  (d/q '[:find [?a ...]
         :in $ ?from ?to
         :where
         [?a :kontor.custody.activity/day ?d]
         [(<= ?from ?d)]
         [(< ?d ?to)]]
       db from to))

(defn- waived? [db a]
  (let [e (d/entity db a)]
    (or (seq (:kontor.custody.waiver/_activity e))
        (some-> (:kontor.custody.activity/event e) :kontor.custody.waiver/_event seq))))

(defn- price-activity
  "{:rate :price :amount :free?} for activity entity `a`, or nil without a rate."
  [db a]
  (let [dep (get-in a [:kontor.custody.activity/depositor :db/id])
        basis (:kontor.custody.activity/basis a)
        day (:kontor.custody.activity/day a)]
    (when-let [r (rate-for db dep basis day)]
      (let [rate (d/entity db r)
            price (:kontor.custody.rate/price rate)
            free-days (:kontor.custody.rate/free-days rate)
            unit (get-in a [:kontor.custody.activity/unit :db/id])
            since (when (and free-days unit) (some-> (status/arrival db unit) day-start))
            free? (boolean (and since (< (quot (- (.getTime ^Date day) (.getTime since)) day-ms)
                                         free-days)))
            amount (if free?
                     0M
                     (.setScale (* (bigdec (:kontor.custody.activity/qty a)) price) 2 RoundingMode/HALF_EVEN))]
        {:rate r :price price :amount amount :free? free?}))))

(defn rate!
  "Price every activity dated in `[from, to)`. Returns
   `{:charged n :unrated [activity-id …] :deltas [{:activity :invoiced :now}]}`.
   Re-runnable. A voided activity loses its unbilled charge; an invoiced
   charge is never changed, a different result is a delta."
  [conn {:keys [from to]}]
  (let [db (d/db conn)
        result (reduce
                (fn [acc a-eid]
                  (let [a (d/entity db a-eid)
                        id (:kontor.custody.activity/id a)
                        charge (d/entity db [:kontor.custody.charge/id id])
                        invoiced? (some? (:kontor.custody.charge/invoice-line charge))
                        voided? (some? (:kontor.custody.activity/voided-by a))
                        priced (when-not (or voided? (waived? db a-eid)) (price-activity db a))
                        now-amount (or (:amount priced) 0M)]
                    (cond
                      invoiced?
                      (if (== now-amount (:kontor.custody.charge/amount charge))
                        acc
                        (update acc :deltas conj {:activity id
                                                  :invoiced (:kontor.custody.charge/amount charge)
                                                  :now now-amount}))

                      (or voided? (waived? db a-eid))
                      (cond-> acc charge (update :tx conj [:db/retractEntity (:db/id charge)]))

                      (nil? priced)
                      (update acc :unrated conj id)

                      :else
                      (-> acc
                          (update :charged inc)
                          (update :tx conj {:kontor.custody.charge/id id
                                            :kontor.custody.charge/activity a-eid
                                            :kontor.custody.charge/rate (:rate priced)
                                            :kontor.custody.charge/price (:price priced)
                                            :kontor.custody.charge/amount (:amount priced)
                                            :kontor.custody.charge/free? (:free? priced)})))))
                {:charged 0 :unrated [] :deltas [] :tx []}
                (activities-in db from to))]
    (when (seq (:tx result)) (d/transact conn (:tx result)))
    (-> result (dissoc :tx) (update :unrated (comp vec sort)))))

(defn waive!
  "Explicitly not billed, and still accounted for: an `:activity` id or an
   `:event` id, with a reason and who decided."
  [conn {:keys [activity event reason actor]}]
  (when-not (and reason actor)
    (refuse ::reason-required "A waiver needs a reason and an actor" {}))
  (d/transact conn [(cond-> {:kontor.custody.waiver/id (str (or activity event))
                             :kontor.custody.waiver/reason reason
                             :kontor.custody.waiver/actor actor}
                      activity (assoc :kontor.custody.waiver/activity
                                      [:kontor.custody.activity/id activity])
                      event (assoc :kontor.custody.waiver/event [:kontor.custody.event/id event]))]))

;; ============================================================================
;; Invoice
;; ============================================================================

(defn- period-range [db period]
  (let [p (or (d/entity db [:kontor.custody.period/id period])
              (refuse ::unknown-period "Unknown billing period" {:period period}))]
    [(:kontor.custody.period/start p) (:kontor.custody.period/end p)]))

(defn- unbilled-charges
  "[[charge-eid basis qty price amount depositor-ext] …] rated, priced above
   zero and on no invoice, for activities dated in `[from, to)`."
  [db from to]
  (d/q '[:find ?c ?b ?q ?p ?amt ?dep
         :in $ ?from ?to
         :where
         [?a :kontor.custody.activity/day ?d]
         [(<= ?from ?d)]
         [(< ?d ?to)]
         (not [?a :kontor.custody.activity/voided-by _])
         [?c :kontor.custody.charge/activity ?a]
         [?c :kontor.custody.charge/amount ?amt]
         [(> ?amt 0M)]
         (not [?c :kontor.custody.charge/invoice-line _])
         [?a :kontor.custody.activity/basis ?b]
         [?a :kontor.custody.activity/qty ?q]
         [?c :kontor.custody.charge/price ?p]
         [?a :kontor.custody.activity/depositor ?de]
         [?de :kontor.partner/external-id ?dep]]
       db from to))

(defn- assert-draft-charges
  "Run in the writer before the draft or its links are inserted."
  [db charge-ids]
  (when-let [claimed (some #(when (:kontor.custody.charge/invoice-line (d/entity db %)) %) charge-ids)]
    (refuse ::charges-changed "A charge already belongs to an invoice. Retry the draft." {:charge claimed}))
  [])

(defn draft-invoice!
  "A kontor draft invoice for `depositor`'s unbilled charges in billing
   period `period`: one line per (basis, price), every charge linked to its
   line in the same transaction. Returns `{:invoice-eid :charges n}`, or nil
   when there is nothing to bill. Opts: `:invoice-id` (external id),
   `:issue-date`, `:seller` (partner eid), `:currency` (default \"CAD\"),
   `:vat-rate` (for the draft's totals; the country's posting builder
   computes the tax it posts)."
  [conn {:keys [depositor period invoice-id issue-date seller currency vat-rate]
         :or {currency "CAD" vat-rate 0M}}]
  (let [db (d/db conn)
        [from to] (period-range db period)
        charges (filter #(= depositor (peek %)) (unbilled-charges db from to))]
    (when (seq charges)
      (let [groups (sort-by key (group-by (fn [[_ b _ p]] [(str (symbol b)) p]) charges))
            lines (vec (for [[[label price] cs] groups]
                         {:kontor.invoice-line/name label
                          :kontor.invoice-line/description (str label " — " period)
                          :kontor.invoice-line/quantity (reduce + 0M (map #(nth % 2) cs))
                          :kontor.invoice-line/unit-price price
                          :kontor.invoice-line/vat-rate (bigdec vat-rate)}))
            [inv & line-tx :as tx] (invoice/create-tx-data
                                    db (cond-> {:kontor.invoice/external-id invoice-id
                                                :kontor.invoice/issue-date issue-date
                                                :kontor.invoice/buyer [:kontor.partner/external-id depositor]
                                                :kontor.invoice/currency currency
                                                :kontor.invoice/lines lines}
                                         seller (assoc :kontor.invoice/seller seller)))
            links (mapcat (fn [[_ cs] line]
                            (for [[c] cs] {:db/id c :kontor.custody.charge/invoice-line (:db/id line)}))
                          groups line-tx)
            guard [:db.fn/call assert-draft-charges (mapv first charges)]
            report (validation/transact-with-validation conn (into (into [guard] tx) links))]
        {:invoice-eid (get-in report [:tempids (:db/id inv)])
         :charges (count charges)}))))

;; ============================================================================
;; Leakage
;; ============================================================================

(defn- billable-steps [db]
  (set (d/q '[:find [?s ...] :where [_ :kontor.custody.rule/step ?s]] db)))

(defn leakage
  "What fell through between custody and the invoice, for `[from, to)`:
     :unrated        activities with no charge (no rate: master data missing)
     :uninvoiced     charges above zero on no invoice line
     :uncaptured     events of a billable step with no activity and no waiver
     :storage-gaps   stored unit-days with no storage row
     :credit-needed  voided activities whose charge was already invoiced
   Deterministic queries; an agent explains them and drafts fixes."
  [db {:keys [from to]}]
  (let [acts (activities-in db from to)
        live (remove #(or (:kontor.custody.activity/voided-by (d/entity db %)) (waived? db %)) acts)
        charge-of #(d/entity db [:kontor.custody.charge/id (:kontor.custody.activity/id (d/entity db %))])
        steps (billable-steps db)]
    {:unrated (vec (sort (for [a live :when (nil? (charge-of a))]
                           (:kontor.custody.activity/id (d/entity db a)))))
     :uninvoiced (vec (sort (for [a live
                                  :let [c (charge-of a)]
                                  :when (and c (pos? (:kontor.custody.charge/amount c))
                                             (nil? (:kontor.custody.charge/invoice-line c)))]
                              (:kontor.custody.charge/id c))))
     :uncaptured (vec (sort (for [[e id step] (d/q '[:find ?e ?id ?s
                                                     :in $ ?from ?to
                                                     :where
                                                     [?e :kontor.custody.event/time ?t]
                                                     [(<= ?from ?t)]
                                                     [(< ?t ?to)]
                                                     [?e :kontor.custody.event/step ?s]
                                                     [?e :kontor.custody.event/id ?id]
                                                     (not [_ :kontor.custody.waiver/event ?e])]
                                                   db from to)
                                  :when (and (steps step) (not (ledger/declared-in-error? db e))
                                             (some #(nil? (d/entity db [:kontor.custody.activity/id
                                                                        (:kontor.custody.activity/id %)]))
                                                   (ledger/expected-activities db e)))]
                              (str id))))
     :storage-gaps (vec (for [t (range (.getTime ^Date (day-start from)) (.getTime ^Date to) day-ms)
                              row (storage-rows db (Date. (long t)))
                              :let [id (:kontor.custody.activity/id row)]
                              :when (not (d/entity db [:kontor.custody.activity/id id]))]
                          id))
     :credit-needed (vec (sort (for [a acts
                                     :let [c (charge-of a)]
                                     :when (and (:kontor.custody.activity/voided-by (d/entity db a))
                                                (:kontor.custody.charge/invoice-line c))]
                                 (:kontor.custody.charge/id c))))}))

;; ============================================================================
;; Accrual of unbilled revenue
;; ============================================================================

(def default-accrual-accounts
  {:unbilled "Assets:Unbilled-Receivables:Warehousing"
   :income-prefix "Income:Warehousing"})

(defn accrue-unbilled!
  "Book the period's rated-but-unbilled charges as revenue at its end
   (Dr unbilled receivables / Cr warehousing income per class — the basis's
   namespace, e.g. storage, handling — per depositor), reversed on the next
   period's first day, through kontor.metering's idempotent summarizer.
   Opts: `:period`, `:journal`, `:commodity` (keyword, default :CAD),
   `:accounts`. Returns metering's `{:posted :skipped}`."
  [conn {:keys [period journal commodity accounts] :or {commodity :CAD}}]
  (let [db (d/db conn)
        [from to] (period-range db period)
        {:keys [unbilled income-prefix]} (merge default-accrual-accounts accounts)
        rows (for [[_ b _ _ amt dep] (unbilled-charges db from to)]
               {:money (m/money amt commodity)
                :settlement :postpaid
                :dimensions {:project dep :basis b}})
        config {:period-key period
                :effective-date (Date. (dec (.getTime ^Date to)))
                :reverse-on to
                :journal journal
                :id-prefix "kontor-custody-unbilled"
                :narration "Unbilled warehousing revenue"
                :classify (fn [dims] (keyword (namespace (:basis dims))))
                :legs (fn [{:keys [class]}]
                        {:debit [unbilled :asset]
                         :credit [(str income-prefix ":" (str/capitalize (name class))) :income]})}]
    (if (empty? rows)
      {:posted [] :skipped []}
      (do (metering/ensure-accounts! conn rows config)
          (metering/summarize! conn rows config)))))
