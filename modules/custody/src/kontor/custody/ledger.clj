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
     8. Closed periods — no event, and no line, dated inside a closed
        billing period.
   plus handling-unit coherence, segregation, the release gate, the carrier
   check and allocation closing.

   Corrections never edit. An :error-declaration (EPCIS) names an earlier
   event; the writer reverses that event's lines AT ITS OWN valid time, so
   every projection reads as if it had not happened while the tx-time axis
   keeps what the book believed. A :cycle-counting event carries counted
   figures for a whole bin; the writer reads the book as of the count's
   time and books each variance to :loss or :found. Both derive their lines
   inside the transaction. `record-events!` records several events in one
   transaction (a declaration with its corrective event, or a batch of
   scans), each checked against the book the events before it left.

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
            [kontor.custody.capture :as capture]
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
                    (refuse ::unknown-reference "Unknown location" {:location location}))
        physical? (not (virtual-location? db loc-e))]
    {:key k
     :eid (:db/id (d/entity db [:kontor.custody.position/key k]))
     :physical? physical?
     :facility (when physical? (first location))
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

(defn- position-map
  "A position entity as the map lines take."
  [db p]
  (dissoc (describe-position db p) :virtual?))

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
                       :units :flags-set :flags-unset :corrects :note :order :carrier :closes
                       :refers-to :count])
      (update :count (fn [c]
                       (some-> c
                               (update :counted
                                       (fn [cs]
                                         (->> cs
                                              (map (fn [x]
                                                     [(position-key (assoc x :location (:location c)))
                                                      (str (qty (:qty x)))]))
                                              sort vec))))))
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

(def derived-steps
  "Steps whose lines the writer derives from the book, inside the
   transaction, instead of taking them from the caller."
  #{:error-declaration :cycle-counting})

(defn- check-shape! [{:keys [id step time lines corrects count]}]
  (when-not (uuid? id) (refuse ::invalid-event "Event :id must be a UUID" {:id id}))
  (when-not (keyword? step) (refuse ::invalid-event "Event :step must be a keyword" {:step step}))
  (when-not (inst? time) (refuse ::invalid-event "Event :time must be an instant" {:time time}))
  (when (and (derived-steps step) (seq lines))
    (refuse ::invalid-event "The writer derives this step's lines; send none" {:step step}))
  (when (and (= :error-declaration step) (not (uuid? corrects)))
    (refuse ::invalid-event "An error declaration names the event it corrects (:corrects)" {}))
  (when (not= (= :cycle-counting step) (some? count))
    (refuse ::invalid-event "A :cycle-counting event, and only one, carries :count" {:step step}))
  (doseq [{q :qty :as c} (:counted count)]
    (when (or (nil? q) (neg? (bigdec q)))
      (refuse ::invalid-event "Counted quantities are zero or more" {:counted c})))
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

(defn- check-non-negative!
  "`ks` are the keys of the physical positions a transaction takes from;
   `db` holds the transaction's lines except `pending` (resolved lines not
   yet in it). Each position must stay at or above zero at every valid
   time, including times after a backdated line."
  [db ks pending]
  (let [by-key (group-by :key pending)]
    (doseq [k ks
            :let [e (:db/id (d/entity db [:kontor.custody.position/key k]))
                  low (min-running-balance (into (if e (position-history db e) [])
                                                 (map (juxt :time :qty))
                                                 (by-key k)))]
            :when (neg? low)]
      (refuse ::negative-stock "Not enough stock on the position at this or a later time"
              {:position k :lowest-balance low}))))

(defn closed-period-at
  "The id of the closed billing period containing instant `t`, if any."
  [db ^Date t]
  (d/q '[:find ?id .
         :in $ ?t
         :where
         [?p :kontor.custody.period/closed-at _]
         [?p :kontor.custody.period/start ?s]
         [(<= ?s ?t)]
         [?p :kontor.custody.period/end ?e]
         [(< ?t ?e)]
         [?p :kontor.custody.period/id ?id]]
       db t))

(defn- check-open-period!
  "Invariant 8: nothing is dated inside a closed billing period — neither the
   event nor any of its lines (an error declaration's lines are dated at the
   corrected event's time)."
  [db time resolved]
  (doseq [t (distinct (cons time (map :time resolved)))]
    (when-let [p (closed-period-at db t)]
      (refuse ::period-closed
              (str "Billing period " p " is closed; record a compensating event dated now, "
                   "with :refers-to naming the time it is about")
              {:period p :time t}))))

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
;; Derived lines: error declarations and counts
;; ============================================================================

(defn declared-in-error?
  "The error declaration naming event `e`, if one is recorded."
  [db e]
  (d/q '[:find ?d .
         :in $ ?e
         :where
         [?d :kontor.custody.event/corrects ?e]
         [?d :kontor.custody.event/step :error-declaration]]
       db e))

(defn expected-activities
  "Activity rows the current handling rules imply for a recorded event."
  [db eid]
  (let [event (d/entity db eid)
        lines (for [line (:kontor.custody.line/_event event)
                    :let [pos (:kontor.custody.line/position line)
                          loc (:kontor.custody.position/location pos)
                          facility (:kontor.facility-location/facility loc)
                          physical? (not= :virtual (:kontor.facility/type facility))]]
                {:group [(get-in pos [:kontor.custody.position/depositor :db/id])
                         (get-in pos [:kontor.custody.position/unit :db/id])
                         (get-in pos [:kontor.custody.position/item :db/id])
                         (:kontor.custody.position/lot pos)]
                 :location-eid (:db/id loc)
                 :physical? physical?
                 :facility (when physical? (:kontor.facility/code facility))
                 :hu-eid (get-in pos [:kontor.custody.position/hu :db/id])
                 :qty (:kontor.custody.line/qty line)})]
    (capture/activities-tx db {:id (:kontor.custody.event/id event)
                               :step (:kontor.custody.event/step event)
                               :time (:kontor.custody.event/time event)}
                           eid lines
                           (location-eid db (virtual :outside-in))
                           (location-eid db (virtual :outside-out)))))

(defn- error-declaration-lines
  "EPCIS error declaration: event `corrects` should never have been
   recorded. Its lines are reversed AT ITS OWN valid time, so every
   projection (on-hand, as of any valid time) reads as if it had not
   happened, while the tx-time axis still shows what the book believed."
  [db corrects]
  (let [e (or (existing-event db corrects)
              (refuse ::unknown-reference "Unknown corrected event" {:corrects corrects}))
        ee (:db/id e)]
    (when (= :error-declaration (:kontor.custody.event/step e))
      (refuse ::not-correctable "An error declaration cannot itself be declared in error" {:corrects corrects}))
    (when (declared-in-error? db ee)
      (refuse ::already-corrected "This event is already declared in error" {:corrects corrects}))
    (when (seq (:kontor.custody.event/closes e))
      (refuse ::not-correctable
              "A pick closed allocations; move the goods back and allocate again instead"
              {:corrects corrects}))
    (mapv (fn [[p q t]] {:position (position-map db p) :qty (- q) :time t})
          (d/q '[:find ?p ?q ?t
                 :in $ ?e
                 :where
                 [?l :kontor.custody.line/event ?e]
                 [?l :kontor.custody.line/position ?p]
                 [?l :kontor.custody.line/qty ?q]
                 [?l :kontor.custody.line/time ?t]]
               db ee))))

(defn- location-balances
  "{position-eid qty} of every position at location `loc-eid` as of valid time `t`."
  [db loc-eid t]
  (into {}
        (d/q '[:find ?p (sum ?q)
               :with ?l
               :in $ ?loc ?cut
               :where
               [?p :kontor.custody.position/location ?loc]
               [?l :kontor.custody.line/position ?p]
               [?l :kontor.custody.line/time ?t]
               [(<= ?t ?cut)]
               [?l :kontor.custody.line/qty ?q]]
             db loc-eid t)))

(defn- count-lines
  "A count is of whole bins: every position at `:location` that is not
   counted is counted as zero. The book's figure is read as of the count's
   valid time (the freeze is a valid-time convention, as in
   kontor.inventory.count) inside the transaction, so a move recorded while
   the count was being keyed in cannot be double-counted. Each variance
   moves to or from the virtual :loss / :found location.
   Returns {:lines [...] :figures [{:position :expected :counted}]}."
  [db time {:keys [location counted]}]
  (let [loc-e (or (location-eid db location)
                  (refuse ::unknown-reference "Unknown location" {:location location}))
        _ (when (virtual-location? db loc-e)
            (refuse ::invalid-event "Only physical locations are counted" {:location location}))
        norm (fn [m] (merge {:item nil :lot nil :hu nil :condition :good}
                            (dissoc m :qty :virtual?) {:location location}))
        expected (into {}
                       (keep (fn [[p q]]
                               (when-not (zero? (.signum ^BigDecimal (bigdec q)))
                                 (let [m (norm (position-map db p))]
                                   [(position-key m) {:position m :expected (bigdec q)}]))))
                       (location-balances db loc-e time))
        counted* (reduce (fn [m c]
                           (let [pm (norm c) k (position-key pm)]
                             (when (contains? m k)
                               (refuse ::invalid-event "A position is counted twice" {:position k}))
                             (assoc m k {:position pm :counted (qty (:qty c))})))
                         {} counted)
        figures (for [k (distinct (concat (keys expected) (keys counted*)))]
                  (merge {:expected 0M :counted 0M} (expected k) (counted* k)))]
    {:figures (vec figures)
     :lines (vec (mapcat (fn [{:keys [position expected counted]}]
                           (let [v (- counted expected)
                                 sink (assoc position :hu nil
                                             :location (virtual (if (neg? v) :loss :found)))]
                             (when-not (zero? v)
                               [{:position position :qty v :time time}
                                {:position sink :qty (- v) :time time}])))
                         figures))}))

(defn- check-corrective!
  "A non-declaration event citing `:corrects` replaces an event that is
   declared in error (in this transaction or before)."
  [db {:keys [step corrects]}]
  (when (and corrects (not= :error-declaration step))
    (let [e (or (existing-event db corrects)
                (refuse ::unknown-reference "Unknown corrected event" {:corrects corrects}))]
      (when-not (declared-in-error? db (:db/id e))
        (refuse ::not-declared
                "A corrective event replaces an event declared in error; declare it first (same batch is fine)"
                {:corrects corrects})))))

;; ============================================================================
;; tx-data
;; ============================================================================

(defn- unit-eids [db units]
  (mapv #(eid! db [:kontor.custody.unit/id %] "custody unit") units))

(defn- prepare-event
  "Check `ev` against `db` (every invariant but non-negativity, which is
   checked on the transaction's end state) and return `{:tx … :resolved …}`, or nil
   when the same event was already recorded."
  [db ev]
  (check-shape! ev)
  (status/check-flag-changes! ev)
  (let [hash (content-hash ev)]
    (if-let [prior (existing-event db (:id ev))]
      (when-not (= hash (:kontor.custody.event/content-hash prior))
        (refuse ::conflicting-replay "Event id already recorded with different content"
                {:id (:id ev)}))
      (let [{:keys [id step time actor read-point reason refs evidence units
                    flags-set flags-unset corrects note refers-to]} ev
            {:keys [figures] derived :lines} (case step
                                               :error-declaration {:lines (error-declaration-lines db corrects)}
                                               :cycle-counting (count-lines db time (:count ev))
                                               nil)
            lines (or derived (:lines ev))
            resolve (fn [{:keys [position] :as l}]
                      (assoc (resolve-position db position)
                             :qty (qty (:qty l))
                             ;; only derived lines carry their own time
                             :time (or (when derived (:time l)) time)))
            resolved (mapv resolve lines)
            figures (mapv #(assoc % :resolved (resolve-position db (:position %))) figures)]
        (check-corrective! db ev)
        (check-open-period! db time resolved)
        (check-conservation! step resolved)
        (check-hu-coherence! db resolved)
        (status/check-segregation! db time resolved)
        (let [out (location-eid db (virtual :outside-out))]
          (status/check-release-gate! db time resolved out)
          (check-carrier! db ev resolved out))
        (check-closes! db (:closes ev))
        (let [ev-id (str "event/" id)
              positions (vals (into {} (map (juxt :key :tx))
                                    (concat resolved (map :resolved figures))))
              billing (concat
                       (capture/activities-tx db ev ev-id resolved
                                              (location-eid db (virtual :outside-in))
                                              (location-eid db (virtual :outside-out)))
                       (when (= :error-declaration step)
                         (capture/void-tx db (:db/id (existing-event db corrects)) ev-id)))]
          {:resolved resolved
           :tx (-> (vec positions)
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
                           refers-to (assoc :kontor.custody.event/refers-to refers-to)
                           note (assoc :kontor.custody.event/note note)
                           (:order ev) (assoc :kontor.custody.event/order
                                              (eid! db [:kontor.custody.order/id (:order ev)] "order"))
                           (:carrier ev) (assoc :kontor.custody.event/carrier (:carrier ev))))
                   (into (map (fn [a] {:kontor.custody.allocation/id a
                                       :kontor.custody.allocation/closed-by ev-id})
                              (:closes ev)))
                   (into (map (fn [{:keys [key qty time]}]
                                {:kontor.custody.line/event ev-id
                                 :kontor.custody.line/position (str "pos/" key)
                                 :kontor.custody.line/qty qty
                                 :kontor.custody.line/time time})
                              resolved))
                   (into (map (fn [{:keys [expected counted] {:keys [key]} :resolved}]
                                {:kontor.custody.count/event ev-id
                                 :kontor.custody.count/position (str "pos/" key)
                                 :kontor.custody.count/expected expected
                                 :kontor.custody.count/counted counted})
                              figures))
                   (into billing))})))))

(defn- taken-from
  "Keys of the physical positions that `resolved` lines take from."
  [resolved]
  (into #{} (comp (filter #(and (:physical? %) (neg? (:qty %)))) (map :key)) resolved))

(defn events-tx-data
  "Check `evs`, in order, against `db` and return the tx-data that records
   them as ONE transaction, or `[]` when all were already recorded. Each
   event is checked against the book as the events before it left it, so
   an error declaration and its corrective event can travel together;
   non-negativity is checked on the end state. Throws on any invariant.
   This is the eager check; the transaction repeats it (`record-events!`)."
  [db evs]
  (let [[db' tx resolved]
        (reduce (fn [[db' tx resolved] ev]
                  (if-let [{t :tx r :resolved} (prepare-event db' ev)]
                    [(d/db-with db' t) (into tx t) (into resolved r)]
                    [db' tx resolved]))
                [db [] []] evs)]
    (check-non-negative! db' (taken-from resolved) [])
    tx))

(defn event-tx-data
  "`events-tx-data` of one event."
  [db ev]
  (events-tx-data db [ev]))

(defn- taken-by-events
  "Keys of the physical positions the recorded events `ids` take from."
  [db ids]
  (if (empty? ids)
    #{}
    (set (d/q '[:find [?k ...]
                :in $ [?id ...]
                :where
                [?e :kontor.custody.event/id ?id]
                [?l :kontor.custody.line/event ?e]
                [?l :kontor.custody.line/qty ?q]
                [(< ?q 0M)]
                [?l :kontor.custody.line/position ?p]
                [?p :kontor.custody.position/location ?loc]
                [?loc :kontor.facility-location/facility ?f]
                [?f :kontor.facility/type ?ft]
                [(not= ?ft :virtual)]
                [?p :kontor.custody.position/key ?k]]
              db ids))))

(defn apply-event
  "Transactor function, one call per event: the authoritative check
   against the db the transaction has built so far (datahike hands each
   `:db.fn/call` the db with the earlier calls' datoms), composed with the
   kernel gate's validators (actor resolution, period locks).

   The batch's LAST call gets `earlier`, the ids of the batch's other
   events, and checks non-negativity on the end state: their lines are in
   `db`, its own are still pending. (A separate final call would do, but
   each `:db.fn/call` costs datahike ~25 ms.)"
  ([db ev] (apply-event db ev []))
  ([db ev earlier]
   (let [{:keys [tx resolved]} (prepare-event db ev)]
     (when earlier
       (check-non-negative! db (into (taken-by-events db earlier) (taken-from resolved)) resolved))
     (if (seq tx) (validation/validate-and-apply db tx) []))))

(defn- normalize [ev] (update ev :lines vec))

(defn transaction
  "The tx-data `record-events!` transacts for `evs`: one checking call per
   event; the last also checks non-negativity on the end state."
  [evs]
  (let [evs (mapv normalize evs)]
    (conj (mapv (fn [ev] [:db.fn/call apply-event ev nil]) (butlast evs))
          [:db.fn/call apply-event (peek evs) (mapv :id (butlast evs))])))

(defn record-events!
  "Record several custody events in one transaction: all or none. Returns
   `{:status :recorded|:duplicate :event-ids [...] :tx-report r}`
   (`:duplicate` when every event was already recorded). Refusals as for
   `record-event!`."
  [conn evs]
  (let [evs (mapv normalize evs)
        eager (events-tx-data (d/db conn) evs)]
    (if (empty? eager)
      {:status :duplicate :event-ids (mapv :id evs)}
      (let [report (d/transact conn (transaction evs))
            ;; A replay that lost the race to its twin applies [] in the
            ;; transactor, leaving only the transaction's own instant datom.
            recorded? (> (count (:tx-data report)) 1)]
        {:status (if recorded? :recorded :duplicate)
         :event-ids (mapv :id evs)
         :tx-report report}))))

(defn record-event!
  "Record one custody event. Returns
   `{:status :recorded|:duplicate :event-id id :tx-report r}`.
   Throws `ex-info` with `:type` in `ex-data` on a refusal found eagerly;
   a refusal found only inside the transaction (a race) carries the type in
   its message."
  [conn ev]
  (-> (record-events! conn [ev])
      (dissoc :event-ids)
      (assoc :event-id (:id ev))))

(defn new-event-id [] (UUID/randomUUID))

;; ============================================================================
;; Projection: on-hand
;; ============================================================================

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
