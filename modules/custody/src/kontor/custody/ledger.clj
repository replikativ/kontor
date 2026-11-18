(ns kontor.custody.ledger
  "The custody ledger's single writer and its stock projection (ADR-173).

   `record-event!` is the ONLY way custody facts enter the book. It checks
   the ledger's invariants twice: once eagerly against the current db (so
   the caller gets a refusal with its `ex-data` intact), and once inside the
   transaction as a `:db.fn/call` against the db value the transactor
   actually applies to. Only the second check is authoritative: two
   scanners racing for the last ten cartons both pass the first one.

   Invariants enforced here (numbering from ADR-173):
     1. Append-only — the writer only ever asserts new events and lines.
     2. Conservation — per (depositor, unit, item, lot) an event's lines sum
        to zero, counting virtual locations; only :transfer-ownership may
        move quantity between depositors, and it must conserve per
        (unit, item, lot).
     3. Non-negativity — no position at a PHYSICAL location is negative at
        any valid time, including times after a backdated event.
     7. Idempotency — re-sending an event id with the same content is a
        no-op; with different content it is refused.

   Positions are given as maps of external identifiers:
     {:depositor \"D-1\"            ; :kontor.partner/external-id
      :unit      \"HB-0001\"        ; :kontor.custody.unit/id
      :item      \"SKU-9\"          ; optional, the depositor's sku
      :lot       \"L-2026-11\"      ; optional
      :hu        \"PLT-7\"          ; optional, :kontor.custody.hu/id
      :location  [\"DC\" \"A-01\"]  ; [facility code, bin seq-id]
      :condition :good}            ; default :good"
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [kontor.custody.status :as status]
            [kontor.validation :as validation])
  (:import [java.math BigDecimal]
           [java.security MessageDigest]
           [java.util Date UUID]))

;; ============================================================================
;; Virtual locations
;; ============================================================================

(def virtual-facility "CUSTODY-VIRTUAL")

(def virtual-locations
  "Where goods are when they are not on a shelf of ours. Receipts come from
   :outside-in, shipments go to :outside-out, shrinkage to :loss, a found
   carton from :found."
  {:outside-in  "outside-in"
   :outside-out "outside-out"
   :loss        "loss"
   :found       "found"
   :in-transit  "in-transit"})

(defn virtual
  "The location vector of a virtual location, e.g. `(virtual :outside-in)`."
  [k]
  [virtual-facility (or (virtual-locations k)
                        (throw (ex-info "Unknown virtual location" {:location k})))])

(defn ensure-virtual-locations!
  "Create the virtual facility and its bins. Idempotent."
  [conn]
  (d/transact conn
              (into [{:db/id "vf"
                      :kontor.facility/code virtual-facility
                      :kontor.facility/name "Custody virtual locations"
                      :kontor.facility/type :virtual}]
                    (for [seq-id (vals virtual-locations)]
                      {:kontor.facility-location/facility "vf"
                       :kontor.facility-location/seq-id seq-id
                       :kontor.facility-location/type :staging}))))

;; ============================================================================
;; Resolution
;; ============================================================================

(defn- refuse [type msg data]
  ;; The :type is repeated in the message on purpose: inside the
  ;; transactor datahike flattens ex-info into its message string.
  (throw (ex-info (str "[" type "] " msg) (assoc data :type type))))

(defn- location-eid [db [facility seq-id]]
  (d/q '[:find ?l .
         :in $ ?code ?seq
         :where
         [?f :kontor.facility/code ?code]
         [?l :kontor.facility-location/facility ?f]
         [?l :kontor.facility-location/seq-id ?seq]]
       db facility seq-id))

(defn- virtual-location? [db loc-eid]
  (= :virtual (d/q '[:find ?t .
                     :in $ ?l
                     :where
                     [?l :kontor.facility-location/facility ?f]
                     [?f :kontor.facility/type ?t]]
                   db loc-eid)))

(defn- eid! [db lookup what]
  (or (:db/id (d/entity db lookup))
      (refuse ::unknown-reference (str "Unknown " what) {:lookup lookup})))

(def ^:private absent "∅")

(defn position-key
  "Deterministic identity of a stock position. Every dimension is part of
   the key, absent ones as a sentinel, so two lines on the same stock
   always land on the same position entity."
  [{:keys [depositor unit item lot hu location condition]}]
  (str/join "|" [depositor unit (or item absent) (or lot absent) (or hu absent)
                 (str/join "/" location) (name (or condition :good))]))

(defn- resolve-position
  "Position map → {:key :eid? :tx :physical? :location-eid …}. `:tx` upserts
   the position entity by its key."
  [db {:keys [depositor unit item lot hu location condition] :as pos}]
  (let [k       (position-key pos)
        dep     (eid! db [:kontor.partner/external-id depositor] "depositor")
        unit-e  (eid! db [:kontor.custody.unit/id unit] "custody unit")
        item-e  (when item (eid! db [:kontor.custody.item/key (str depositor "|" item)] "item"))
        hu-e    (when hu (eid! db [:kontor.custody.hu/id hu] "handling unit"))
        loc-e   (or (when (vector? location) (location-eid db location))
                    (refuse ::unknown-reference "Unknown location" {:location location}))]
    {:key k
     :eid (:db/id (d/entity db [:kontor.custody.position/key k]))
     :physical? (not (virtual-location? db loc-e))
     :location-eid loc-e
     :unit-eid unit-e
     :hu-eid hu-e
     :group [dep unit-e item-e lot]
     :tx (cond-> {:db/id (str "pos/" k)
                  :kontor.custody.position/key k
                  :kontor.custody.position/depositor dep
                  :kontor.custody.position/unit unit-e
                  :kontor.custody.position/location loc-e
                  :kontor.custody.position/condition (or condition :good)}
           item-e (assoc :kontor.custody.position/item item-e)
           lot    (assoc :kontor.custody.position/lot lot)
           hu-e   (assoc :kontor.custody.position/hu hu-e))}))

;; ============================================================================
;; Canonical form + content hash (invariant 7)
;; ============================================================================

(defn- qty ^BigDecimal [q]
  (let [b (bigdec q)]
    (if (zero? (.signum b)) 0M (.stripTrailingZeros b))))

(defn- canonical
  "The event as a sorted value, so equal content prints equally."
  [ev]
  (-> (select-keys ev [:id :step :time :actor :read-point :reason :refs :evidence
                       :units :flags-set :flags-unset :corrects :note :order :carrier :closes])
      (update :closes #(some-> % sort vec))
      (update :refs #(some-> % sort vec))
      (update :evidence #(some-> % sort vec))
      (update :units #(some-> % sort vec))
      (update :flags-set #(some-> % sort vec))
      (update :flags-unset #(some-> % sort vec))
      (assoc :lines (->> (:lines ev)
                         (map (fn [line]
                                [(position-key (:position line)) (str (qty (:qty line)))]))
                         sort vec))
      (->> (into (sorted-map)))))

(defn content-hash [ev]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (pr-str (canonical ev)) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) bs))))

;; ============================================================================
;; Invariants
;; ============================================================================

(defn- check-shape! [{:keys [id step time lines]}]
  (when-not (uuid? id) (refuse ::invalid-event "Event :id must be a UUID" {:id id}))
  (when-not (keyword? step) (refuse ::invalid-event "Event :step must be a keyword" {:step step}))
  (when-not (inst? time) (refuse ::invalid-event "Event :time must be an instant" {:time time}))
  (doseq [{:keys [position qty]} lines]
    (when-not (map? position) (refuse ::invalid-event "Line without :position" {:line position}))
    (when (or (nil? qty) (zero? (.signum (bigdec qty))))
      (refuse ::invalid-event "Line quantity must be non-zero" {:position position}))))

(defn- check-conservation! [step resolved]
  (let [group (if (= :transfer-ownership step)
                (fn [{[_ unit item lot] :group}] [unit item lot])
                :group)
        sums (reduce (fn [m {:keys [qty] :as r}]
                       (update m (group r) (fnil + 0M) qty))
                     {} resolved)
        unbalanced (into {} (remove (comp zero? val)) sums)]
    (when (seq unbalanced)
      (refuse ::unbalanced "Event lines do not balance per stock identity"
              {:step step :unbalanced unbalanced}))))

(defn- position-history
  "[[time qty] …] of every line on position `pos-eid`."
  [db pos-eid]
  (map (fn [[_ t q]] [t q])
       (d/q '[:find ?l ?t ?q
              :in $ ?p
              :where
              [?l :kontor.custody.line/position ?p]
              [?l :kontor.custody.line/time ?t]
              [?l :kontor.custody.line/qty ?q]]
            db pos-eid)))

(defn- min-running-balance
  "The lowest balance a position reaches over valid time, given its lines.
   Lines at the same instant count as one step."
  [lines]
  (->> lines
       (reduce (fn [m [t q]] (update m (.getTime ^Date t) (fnil + 0M) q)) (sorted-map))
       vals
       (reductions +)
       (reduce min 0M)))

(defn- check-non-negative! [db time resolved]
  (doseq [[k rs] (group-by :key (filter :physical? resolved))
          :let [delta (reduce + 0M (map :qty rs))]
          :when (neg? delta)]
    (let [history (if-let [e (:eid (first rs))] (position-history db e) [])
          low (min-running-balance (conj history [time delta]))]
      (when (neg? low)
        (refuse ::negative-stock "Not enough stock on the position at this or a later time"
                {:position k :delta delta :lowest-balance low})))))

(defn- hu-balances
  "{location-eid qty} of everything directly on handling unit `hu-eid`."
  [db hu-eid]
  (->> (d/q '[:find ?loc ?q ?l
              :in $ ?hu
              :where
              [?p :kontor.custody.position/hu ?hu]
              [?p :kontor.custody.position/location ?loc]
              [?l :kontor.custody.line/position ?p]
              [?l :kontor.custody.line/qty ?q]]
            db hu-eid)
       (reduce (fn [m [loc q _]] (update m loc (fnil + 0M) q)) {})))

(defn- check-hu-coherence!
  "A handling unit is in one place: after the event, everything on it is at
   one physical location (ADR-173 §6 of the invariants)."
  [db resolved]
  (doseq [[hu rs] (group-by :hu-eid (filter #(and (:hu-eid %) (:physical? %)) resolved))]
    (let [after (reduce (fn [m {:keys [location-eid qty]}] (update m location-eid (fnil + 0M) qty))
                        (hu-balances db hu) rs)
          places (keys (into {} (filter (comp pos? val)) after))]
      (when (> (count places) 1)
        (refuse ::hu-split "A handling unit cannot be in two places; move all of it or unpack first"
                {:hu (:kontor.custody.hu/id (d/entity db hu)) :locations (count places)})))))

(defn- check-carrier!
  "Goods leaving against an order go only to the order's carrier."
  [db {:keys [order carrier]} resolved outside-out-eid]
  (when-let [expected (some-> order (#(d/entity db [:kontor.custody.order/id %]))
                              :kontor.custody.order/carrier)]
    (when (and (some #(and (= outside-out-eid (:location-eid %)) (pos? (:qty %))) resolved)
               (not= expected carrier))
      (refuse ::wrong-carrier "The collecting carrier is not the one named on the order"
              {:order order :expected expected :carrier carrier}))))

(defn- check-closes!
  "Only open allocations can be closed, each once."
  [db closes]
  (doseq [a closes]
    (let [e (d/entity db [:kontor.custody.allocation/id a])]
      (when-not e (refuse ::unknown-reference "Unknown allocation" {:allocation a}))
      (when (:kontor.custody.allocation/closed-by e)
        (refuse ::allocation-closed "Allocation already picked or voided" {:allocation a})))))

(defn- existing-event [db id]
  (d/entity db [:kontor.custody.event/id id]))

;; ============================================================================
;; tx-data
;; ============================================================================

(defn- unit-eids [db units]
  (mapv #(eid! db [:kontor.custody.unit/id %] "custody unit") units))

(defn event-tx-data
  "Check `ev` against `db` and return the tx-data that records it, or `[]`
   when the same event was already recorded. Throws on any invariant."
  [db ev]
  (check-shape! ev)
  (status/check-flag-changes! ev)
  (let [hash (content-hash ev)]
    (if-let [prior (existing-event db (:id ev))]
      (if (= hash (:kontor.custody.event/content-hash prior))
        []
        (refuse ::conflicting-replay "Event id already recorded with different content"
                {:id (:id ev)}))
      (let [{:keys [id step time actor read-point reason refs evidence units
                    flags-set flags-unset corrects note lines]} ev
            resolved (mapv (fn [{:keys [position] :as l}]
                             (assoc (resolve-position db position) :qty (qty (:qty l))))
                           lines)]
        (check-conservation! step resolved)
        (check-non-negative! db time resolved)
        (check-hu-coherence! db resolved)
        (status/check-segregation! db time resolved)
        (let [out (location-eid db (virtual :outside-out))]
          (status/check-release-gate! db time resolved out)
          (check-carrier! db ev resolved out))
        (check-closes! db (:closes ev))
        (let [ev-id "event"
              positions (vals (into {} (map (juxt :key :tx)) resolved))]
          (-> (vec positions)
              (conj (cond-> {:db/id ev-id
                             :kontor.custody.event/id id
                             :kontor.custody.event/step step
                             :kontor.custody.event/time time
                             :kontor.custody.event/content-hash hash}
                      actor (assoc :kontor.custody.event/actor-uid actor)
                      read-point (assoc :kontor.custody.event/read-point read-point)
                      reason (assoc :kontor.custody.event/reason reason)
                      (seq refs) (assoc :kontor.custody.event/refs (set refs))
                      (seq evidence) (assoc :kontor.custody.event/evidence (set evidence))
                      (seq units) (assoc :kontor.custody.event/units (unit-eids db units))
                      (seq flags-set) (assoc :kontor.custody.event/flags-set (set flags-set))
                      (seq flags-unset) (assoc :kontor.custody.event/flags-unset (set flags-unset))
                      corrects (assoc :kontor.custody.event/corrects
                                      (eid! db [:kontor.custody.event/id corrects] "corrected event"))
                      note (assoc :kontor.custody.event/note note)
                      (:order ev) (assoc :kontor.custody.event/order
                                         (eid! db [:kontor.custody.order/id (:order ev)] "order"))
                      (:carrier ev) (assoc :kontor.custody.event/carrier (:carrier ev))))
              (into (map (fn [a] {:kontor.custody.allocation/id a
                                  :kontor.custody.allocation/closed-by ev-id})
                         (:closes ev)))
              (into (map (fn [{:keys [key qty]}]
                           {:kontor.custody.line/event ev-id
                            :kontor.custody.line/position (str "pos/" key)
                            :kontor.custody.line/qty qty
                            :kontor.custody.line/time time})
                         resolved))))))))

(defn apply-event
  "Transactor function: the authoritative check, against the db the
   transaction applies to, composed with the kernel gate's validators
   (actor resolution, period locks)."
  [db ev]
  (let [tx (event-tx-data db ev)]
    (if (seq tx) (validation/validate-and-apply db tx) [])))

(defn record-event!
  "Record one custody event. Returns
   `{:status :recorded|:duplicate :event-id id :tx-report r}`.
   Throws `ex-info` with `:type` in `ex-data` on a refusal found eagerly;
   a refusal found only inside the transaction (a race) carries the type in
   its message."
  [conn ev]
  (let [ev (update ev :lines vec)
        eager (event-tx-data (d/db conn) ev)]
    (if (empty? eager)
      {:status :duplicate :event-id (:id ev)}
      (let [report (d/transact conn [[:db.fn/call apply-event ev]])
            ;; A replay that lost the race to its twin applies [] in the
            ;; transactor, leaving only the transaction's own instant datom.
            recorded? (> (count (:tx-data report)) 1)]
        {:status (if recorded? :recorded :duplicate)
         :event-id (:id ev)
         :tx-report report}))))

(defn new-event-id [] (UUID/randomUUID))

;; ============================================================================
;; Projection: on-hand
;; ============================================================================

(defn- describe-position [db p]
  (let [e (d/entity db p)
        loc (:kontor.custody.position/location e)]
    {:depositor (get-in e [:kontor.custody.position/depositor :kontor.partner/external-id])
     :unit (get-in e [:kontor.custody.position/unit :kontor.custody.unit/id])
     :item (get-in e [:kontor.custody.position/item :kontor.custody.item/sku])
     :lot (:kontor.custody.position/lot e)
     :hu (get-in e [:kontor.custody.position/hu :kontor.custody.hu/id])
     :location [(get-in loc [:kontor.facility-location/facility :kontor.facility/code])
                (:kontor.facility-location/seq-id loc)]
     :condition (:kontor.custody.position/condition e)
     :virtual? (= :virtual (get-in loc [:kontor.facility-location/facility :kontor.facility/type]))}))

(def ^:private forever (Date. Long/MAX_VALUE))

(defn on-hand
  "Stock on hand, derived from the lines. Options:
     :group-by     dimensions to sum over, default every dimension
                   (subset of :depositor :unit :item :lot :hu :location :condition)
     :where        map of dimension → required value
     :as-of-valid  only lines whose event happened at or before this instant
     :as-of-tx     a past database state (tx id or instant)
     :virtual?     include virtual locations (default false)
   Returns {group-map qty} without zero entries."
  ([db] (on-hand db {}))
  ([db {:keys [group-by where as-of-valid as-of-tx virtual?]}]
   (let [db (if as-of-tx (d/as-of db as-of-tx) db)
         dims (or group-by [:depositor :unit :item :lot :hu :location :condition])
         sums (d/q '[:find ?p (sum ?q)
                     :with ?l
                     :in $ ?cut
                     :where
                     [?l :kontor.custody.line/time ?t]
                     [(<= ?t ?cut)]
                     [?l :kontor.custody.line/position ?p]
                     [?l :kontor.custody.line/qty ?q]]
                   db (or as-of-valid forever))]
     (->> sums
          (keep (fn [[p q]]
                  (when-not (zero? (.signum ^BigDecimal (bigdec q)))
                    (let [desc (describe-position db p)]
                      (when (and (or virtual? (not (:virtual? desc)))
                                 (every? (fn [[k v]] (= v (get desc k))) where))
                        [(select-keys desc dims) q])))))
          (reduce (fn [m [g q]] (update m g (fnil + 0M) q)) {})
          (into {} (remove (comp zero? val)))))))
