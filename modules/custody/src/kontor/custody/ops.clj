(ns kontor.custody.ops
  "Warehouse verbs over the custody ledger (ADR-173): what a dock screen, a
   scanner or an agent calls. Each verb builds one event and hands it to
   `kontor.custody.ledger/record-event!`, so every invariant (balance,
   non-negativity, handling-unit coherence, segregation, the release gate,
   the carrier check) applies no matter which surface called it.

   Every verb takes an optional `:id` (a device-minted UUID; retries with
   the same id are no-ops) and `:time` (when it happened; default now)."
  (:require [datahike.api :as d]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.status :as status])
  (:import [java.util Date]))

(defn- now [] (Date.))

(defn- base [step {:keys [id time actor refs evidence note read-point reason]}]
  (cond-> {:id (or id (ledger/new-event-id)) :step step :time (or time (now))}
    actor (assoc :actor actor)
    refs (assoc :refs refs)
    evidence (assoc :evidence evidence)
    note (assoc :note note)
    read-point (assoc :read-point read-point)
    reason (assoc :reason reason)))

(defn- depositor-of [db unit]
  (get-in (d/entity db [:kontor.custody.unit/id unit])
          [:kontor.custody.unit/depositor :kontor.partner/external-id]))

;; ============================================================================
;; Master data
;; ============================================================================

(defn define-unit!
  "A custody unit. `:parent` is another unit's id; `:consignee` a partner
   external id (the importer); `:commodity-class` sets its storage-limit
   clock (`kontor.custody.clocks`)."
  [conn {:keys [id kind depositor parent refs description declared-pieces
                declared-weight-kg declared-volume-m3 consignee commodity-class]}]
  (d/transact conn
              [(cond-> {:kontor.custody.unit/id id
                        :kontor.custody.unit/kind kind
                        :kontor.custody.unit/depositor [:kontor.partner/external-id depositor]}
                 parent (assoc :kontor.custody.unit/parent [:kontor.custody.unit/id parent])
                 consignee (assoc :kontor.custody.unit/consignee [:kontor.partner/external-id consignee])
                 commodity-class (assoc :kontor.custody.unit/commodity-class commodity-class)
                 (seq refs) (assoc :kontor.custody.unit/refs (set refs))
                 description (assoc :kontor.custody.unit/description description)
                 declared-pieces (assoc :kontor.custody.unit/declared-pieces (bigdec declared-pieces))
                 declared-weight-kg (assoc :kontor.custody.unit/declared-weight-kg (bigdec declared-weight-kg))
                 declared-volume-m3 (assoc :kontor.custody.unit/declared-volume-m3 (bigdec declared-volume-m3)))]))

(defn define-hu!
  [conn {:keys [id type parent]}]
  (d/transact conn [(cond-> {:kontor.custody.hu/id id :kontor.custody.hu/type type}
                      parent (assoc :kontor.custody.hu/parent [:kontor.custody.hu/id parent]))]))

(defn define-bin!
  "A bin in a facility, with optional zone kinds (`#{:in-bond :exam …}`)."
  [conn {:keys [facility seq-id type zones]}]
  (let [f (d/q '[:find ?f . :in $ ?c :where [?f :kontor.facility/code ?c]] (d/db conn) facility)]
    (d/transact conn [(cond-> {:kontor.facility-location/facility f
                               :kontor.facility-location/seq-id seq-id
                               :kontor.facility-location/type (or type :bulk)}
                        (seq zones) (assoc :kontor.custody.zone/kinds (set zones)))])))

;; ============================================================================
;; Status
;; ============================================================================

(defn arrive!
  "Units have arrived (the container is in the yard). `:in-bond? true` puts
   them under customs control until release evidence arrives."
  [conn {:keys [units in-bond?] :as opts}]
  (ledger/record-event! conn (cond-> (assoc (base :arriving opts) :units units :lines [])
                               in-bond? (assoc :flags-set #{:in-bond}))))

(defn release-evidence!
  "A release message from the customs gateway, e.g. `:ref \"rns:4711\"`."
  [conn {:keys [units ref] :as opts}]
  (ledger/record-event! conn (assoc (base :release-evidence opts)
                                    :units units :refs [ref] :flags-set #{:released} :lines [])))

(defn hold!
  [conn {:keys [units flag] :as opts}]
  (ledger/record-event! conn (assoc (base :holding opts) :units units :flags-set #{flag} :lines [])))

(defn clear-hold!
  [conn {:keys [units flag] :as opts}]
  (ledger/record-event! conn (assoc (base :holding opts) :units units :flags-unset #{flag} :lines [])))

;; ============================================================================
;; Inbound
;; ============================================================================

(defn receive-event
  "The event `receive!` records, unrecorded (e.g. as a corrective event)."
  [db {:keys [unit to good damaged hu] :as opts}]
  (let [dep (depositor-of db unit)
        p (fn [cond] (cond-> {:depositor dep :unit unit :location to :condition cond}
                       hu (assoc :hu hu)))
        good (or good 0) damaged (or damaged 0)]
    (assoc (base :receiving opts)
           :lines (cond-> [{:position {:depositor dep :unit unit :location (ledger/virtual :outside-in)}
                            :qty (- (+ good damaged))}]
                    (pos? good) (conj {:position (p :good) :qty good})
                    (pos? damaged) (conj {:position (p :damaged) :qty damaged})))))

(defn receive!
  "One tally session for a unit at a location: `:good` and `:damaged`
   pieces, optionally onto a handling unit. Sessions add up; nothing is
   edited. Photos go in `:evidence`."
  [conn opts]
  (ledger/record-event! conn (receive-event (d/db conn) opts)))

(defn receipt-status
  "Tally vs the documents: declared, received (good/damaged), over, short."
  [db unit]
  (let [u (d/entity db [:kontor.custody.unit/id unit])
        declared (or (:kontor.custody.unit/declared-pieces u) 0M)
        by-cond (ledger/on-hand db {:group-by [:condition] :where {:unit unit} :virtual? false})
        ;; received = what came in from outside-in, whatever has happened since
        received (- (get (ledger/on-hand db {:group-by [:unit] :where {:unit unit
                                                                         :location (ledger/virtual :outside-in)}
                                             :virtual? true})
                         {:unit unit} 0M))]
    {:declared declared
     :received received
     :on-hand-good (get by-cond {:condition :good} 0M)
     :on-hand-damaged (get by-cond {:condition :damaged} 0M)
     :over (max 0M (- received declared))
     :short (max 0M (- declared received))}))

;; ============================================================================
;; Moves and handling units
;; ============================================================================

(defn move-event
  "The event `move!` records, unrecorded."
  [db {:keys [unit from to qty condition hu] :as opts}]
  (let [dep (depositor-of db unit)
        p (fn [loc] (cond-> {:depositor dep :unit unit :location loc :condition (or condition :good)}
                      hu (assoc :hu hu)))]
    (assoc (base :storing opts)
           :lines [{:position (p from) :qty (- qty)}
                   {:position (p to) :qty qty}])))

(defn move!
  "Move `qty` of a unit between locations (putaway, replenishment)."
  [conn opts]
  (ledger/record-event! conn (move-event (d/db conn) opts)))

(defn pack!
  "Put `qty` of a unit onto handling unit `hu`, at the location where it is."
  [conn {:keys [unit at hu qty condition] :as opts}]
  (let [dep (depositor-of (d/db conn) unit)
        p {:depositor dep :unit unit :location at :condition (or condition :good)}]
    (ledger/record-event! conn (assoc (base :packing opts)
                                      :lines [{:position p :qty (- qty)}
                                              {:position (assoc p :hu hu) :qty qty}]))))

(defn- hu-tree [db hu-id]
  (let [e (:db/id (d/entity db [:kontor.custody.hu/id hu-id]))
        children (d/q '[:find [?id ...] :in $ ?p
                        :where [?c :kontor.custody.hu/parent ?p] [?c :kontor.custody.hu/id ?id]]
                      db e)]
    (into [hu-id] (mapcat #(hu-tree db %)) children)))

(defn hu-contents
  "Everything on a handling unit and the units nested in it."
  [db hu-id]
  (let [ids (set (hu-tree db hu-id))]
    (into {} (filter (fn [[k _]] (ids (:hu k))))
          (ledger/on-hand db {:group-by [:depositor :unit :item :lot :hu :location :condition]}))))

(defn move-hu!
  "Move a handling unit, and everything nested in it, to `to` in one event."
  [conn {:keys [hu to] :as opts}]
  (let [contents (hu-contents (d/db conn) hu)]
    (when (empty? contents)
      (throw (ex-info "Handling unit is empty" {:type ::empty-hu :hu hu})))
    (ledger/record-event!
     conn (assoc (base :storing opts)
                 :lines (vec (mapcat (fn [[pos q]]
                                       [{:position pos :qty (- q)}
                                        {:position (assoc pos :location to) :qty q}])
                                     contents))))))

;; ============================================================================
;; Outbound: order → allocations → pick → depart
;; ============================================================================

(defn create-order!
  "A release order: the depositor asks for `qty` of `unit` to go to `carrier`."
  [conn {:keys [id unit qty carrier]}]
  (let [db (d/db conn)]
    (d/transact conn [{:kontor.custody.order/id id
                       :kontor.custody.order/depositor
                       [:kontor.partner/external-id (depositor-of db unit)]
                       :kontor.custody.order/unit [:kontor.custody.unit/id unit]
                       :kontor.custody.order/qty (bigdec qty)
                       :kontor.custody.order/carrier carrier}])))

(defn- open-allocations [db]
  (->> (d/q '[:find ?p ?q ?a
              :where
              [?a :kontor.custody.allocation/position ?p]
              [?a :kontor.custody.allocation/qty ?q]
              (not [?a :kontor.custody.allocation/closed-by _])]
            db)
       (reduce (fn [m [p q _]] (update m p (fnil + 0M) q)) {})))

(defn- first-receipt [db pos-eid]
  (or (d/q '[:find (min ?t) . :in $ ?p
             :where [?l :kontor.custody.line/position ?p] [?l :kontor.custody.line/time ?t]]
           db pos-eid)
      (Date. 0)))

(defn available
  "Available to promise per position of `unit`: on hand at a physical
   location, in good condition, minus open allocations. Oldest first."
  [db unit]
  (let [allocated (open-allocations db)]
    (->> (d/q '[:find ?p ?k :in $ ?uid
                :where [?u :kontor.custody.unit/id ?uid]
                [?p :kontor.custody.position/unit ?u]
                [?p :kontor.custody.position/key ?k]
                [?p :kontor.custody.position/condition :good]]
              db unit)
         (keep (fn [[p k]]
                 (let [oh (or (d/q '[:find (sum ?q) . :with ?l :in $ ?p
                                     :where [?l :kontor.custody.line/position ?p]
                                     [?l :kontor.custody.line/qty ?q]] db p) 0M)
                       e (d/entity db p)
                       virtual? (= :virtual (get-in e [:kontor.custody.position/location
                                                      :kontor.facility-location/facility
                                                      :kontor.facility/type]))
                       atp (- (bigdec oh) (get allocated p 0M))]
                   (when (and (not virtual?) (pos? atp))
                     {:position-eid p :key k :atp atp :since (first-receipt db p)}))))
         (sort-by (juxt :since :key)))))

(defn allocate-tx
  "Transactor fn: allocate an order oldest-first against what is available
   in the db the transaction applies to, so two orders cannot promise the
   same cartons."
  [db order-id]
  (let [o (d/entity db [:kontor.custody.order/id order-id])
        unit (get-in o [:kontor.custody.order/unit :kontor.custody.unit/id])
        want (:kontor.custody.order/qty o)
        already (or (d/q '[:find (sum ?q) . :with ?a :in $ ?o
                           :where [?a :kontor.custody.allocation/order ?o]
                           [?a :kontor.custody.allocation/qty ?q]] db (:db/id o)) 0M)
        need (- want (bigdec already))
        plan (loop [left need [a & more] (available db unit) acc []]
               (if (or (not (pos? left)) (nil? a))
                 [left acc]
                 (let [take (min left (:atp a))]
                   (recur (- left take) more (conj acc [a take])))))]
    (when (pos? (first plan))
      (throw (ex-info (str "[" ::insufficient "] Not enough available to allocate")
                      {:type ::insufficient :order order-id :short (first plan)})))
    (vec (for [[a q] (second plan)]
           {:kontor.custody.allocation/id (str order-id "|" (:key a))
            :kontor.custody.allocation/order (:db/id o)
            :kontor.custody.allocation/position (:position-eid a)
            :kontor.custody.allocation/qty q}))))

(defn allocate! [conn order-id]
  (d/transact conn [[:db.fn/call allocate-tx order-id]]))

(defn- order-allocations [db order-id]
  (d/q '[:find ?id ?k ?q :in $ ?oid
         :where [?o :kontor.custody.order/id ?oid]
         [?a :kontor.custody.allocation/order ?o]
         [?a :kontor.custody.allocation/id ?id]
         [?a :kontor.custody.allocation/qty ?q]
         [?a :kontor.custody.allocation/position ?p]
         [?p :kontor.custody.position/key ?k]
         (not [?a :kontor.custody.allocation/closed-by _])]
       db order-id))

(defn- position-of [db k]
  (let [e (d/entity db [:kontor.custody.position/key k])
        loc (:kontor.custody.position/location e)]
    (cond-> {:depositor (get-in e [:kontor.custody.position/depositor :kontor.partner/external-id])
             :unit (get-in e [:kontor.custody.position/unit :kontor.custody.unit/id])
             :location [(get-in loc [:kontor.facility-location/facility :kontor.facility/code])
                        (:kontor.facility-location/seq-id loc)]
             :condition (:kontor.custody.position/condition e)}
      (:kontor.custody.position/lot e) (assoc :lot (:kontor.custody.position/lot e))
      (:kontor.custody.position/item e)
      (assoc :item (get-in e [:kontor.custody.position/item :kontor.custody.item/sku]))
      (:kontor.custody.position/hu e)
      (assoc :hu (get-in e [:kontor.custody.position/hu :kontor.custody.hu/id])))))

(defn pick!
  "Pick an order's open allocations to the staging location `to`."
  [conn order-id {:keys [to] :as opts}]
  (let [db (d/db conn)
        allocs (order-allocations db order-id)]
    (when (empty? allocs)
      (throw (ex-info "Nothing allocated to pick" {:type ::nothing-allocated :order order-id})))
    (ledger/record-event!
     conn (assoc (base :picking opts)
                 :order order-id
                 :closes (mapv first allocs)
                 :lines (vec (mapcat (fn [[_ k q]]
                                       (let [p (position-of db k)]
                                         [{:position p :qty (- q)}
                                          {:position (assoc p :location to) :qty q}]))
                                     allocs))))))

(defn depart!
  "The order's goods leave with `:carrier` from `:from` (staging). The
   writer checks the release gate and that the carrier is the order's."
  [conn order-id {:keys [from carrier] :as opts}]
  (let [db (d/db conn)
        o (d/entity db [:kontor.custody.order/id order-id])
        unit (get-in o [:kontor.custody.order/unit :kontor.custody.unit/id])
        qty (:kontor.custody.order/qty o)
        dep (depositor-of db unit)]
    (ledger/record-event!
     conn (assoc (base :departing opts)
                 :order order-id :carrier carrier
                 :refs (into [(str "order:" order-id)] (:refs opts))
                 :lines [{:position {:depositor dep :unit unit :location from} :qty (- qty)}
                         {:position {:depositor dep :unit unit :location (ledger/virtual :outside-out)}
                          :qty qty}]))))

(defn depart-hus!
  "Handling units (pallets) leave custody whole, everything on and nested
   in them, in one event, with `:carrier`. The release gate applies as for
   any departure; with `:order` the carrier is checked against it. This is
   the distribution centre's release: by pallet, not by piece count."
  [conn {:keys [hus carrier order] :as opts}]
  (let [db (d/db conn)
        contents (mapcat #(hu-contents db %) hus)]
    (when (empty? contents)
      (throw (ex-info "Nothing on these handling units" {:type ::empty-hu :hus hus})))
    (ledger/record-event!
     conn (cond-> (assoc (base :departing opts)
                         :carrier carrier
                         :lines (vec (mapcat (fn [[pos q]]
                                               [{:position pos :qty (- q)}
                                                {:position (assoc pos :hu nil :location (ledger/virtual :outside-out))
                                                 :qty q}])
                                             contents)))
            order (assoc :order order)))))

;; ============================================================================
;; Ownership, corrections, counts, closed periods
;; ============================================================================

(defn transfer-ownership!
  "`qty` of `unit` changes depositor where it stands (947 AG; EPCIS
   ownership change). Both depositors are recorded on the lines; nothing
   moves."
  [conn {:keys [unit at qty to-depositor condition] :as opts}]
  (when-not (:reason opts)
    (throw (ex-info "An ownership transfer needs a :reason" {:type ::reason-required})))
  (let [dep (depositor-of (d/db conn) unit)
        p {:unit unit :location at :condition (or condition :good)}]
    (ledger/record-event! conn (assoc (base :transfer-ownership opts)
                                      :lines [{:position (assoc p :depositor dep) :qty (- qty)}
                                              {:position (assoc p :depositor to-depositor) :qty qty}]))))

(defn declare-error!
  "Declare event `event-id` recorded in error (a wrong scan, the wrong
   house bill). Its lines are reversed at its own time. Corrective events
   (ordinary event maps, e.g. the right scan) go in `:corrective`; they are
   recorded in the same transaction and cite the erroneous event."
  [conn event-id {:keys [corrective] :as opts}]
  (let [decl (assoc (base :error-declaration (merge {:reason :incorrect-data} opts))
                    :corrects event-id :lines [])]
    (ledger/record-events! conn (into [decl] (map #(assoc % :corrects event-id)) corrective))))

(defn adjust!
  "A compensating adjustment, dated now: `qty` of a unit at `at` to `:loss`
   (negative) or from `:found` (positive). Use it for a fact about a closed
   period (with `:refers-to` the time it is about), or for damage and
   shrinkage found outside a count."
  [conn {:keys [unit at qty condition hu] :as opts}]
  (when-not (:reason opts)
    (throw (ex-info "An adjustment needs a :reason" {:type ::reason-required})))
  (let [dep (depositor-of (d/db conn) unit)
        p (cond-> {:depositor dep :unit unit :location at :condition (or condition :good)}
            hu (assoc :hu hu))
        sink (assoc p :hu nil :location (ledger/virtual (if (neg? qty) :loss :found)))]
    (ledger/record-event! conn (assoc (base :adjusting opts)
                                      :refers-to (:refers-to opts)
                                      :lines [{:position p :qty qty}
                                              {:position sink :qty (- qty)}]))))

(defn count-sheet
  "What a counter is asked to count at a bin: the units and handling units
   the book has there, without quantities (a blind count)."
  [db location]
  (->> (ledger/on-hand db {:where {:location location}
                           :group-by [:depositor :unit :item :lot :hu :condition]})
       keys
       (sort-by (juxt :unit :hu :condition))
       vec))

(defn count!
  "A count of the whole bin `at`, as of `:time`: `counted` is a seq of
   `{:unit … :qty … [:hu :condition :item :lot]}`. Anything the book has
   there that is not listed is counted as zero. The writer reads the book's
   figure as of `:time` inside the transaction and books each variance to
   :loss or :found. Recount-safe: retrying with the same `:id` is a no-op."
  [conn {:keys [at counted] :as opts}]
  (let [db (d/db conn)]
    (ledger/record-event!
     conn (assoc (base :cycle-counting (merge {:reason :physical-count} opts))
                 :lines []
                 :count {:location at
                         :counted (mapv #(merge {:depositor (depositor-of db (:unit %))} %) counted)}))))

(defn count-figures
  "Expected vs counted per position for the counting event `event-id`."
  [db event-id]
  (->> (d/q '[:find ?k ?exp ?cnt
              :in $ ?id
              :where
              [?e :kontor.custody.event/id ?id]
              [?c :kontor.custody.count/event ?e]
              [?c :kontor.custody.count/position ?p]
              [?p :kontor.custody.position/key ?k]
              [?c :kontor.custody.count/expected ?exp]
              [?c :kontor.custody.count/counted ?cnt]]
            db event-id)
       (map (fn [[k e c]] {:position k :expected e :counted c :variance (- c e)}))
       (sort-by :position)
       vec))

(defn define-period!
  "A billing period `[start, end)`, open."
  [conn {:keys [id start end]}]
  (d/transact conn [{:kontor.custody.period/id id
                     :kontor.custody.period/start start
                     :kontor.custody.period/end end}]))

(defn close-period!
  "Close a billing period: from now on nothing may be dated inside it
   (invariant 8). Closing is what makes the period's invoice final."
  [conn id]
  (d/transact conn [{:kontor.custody.period/id id
                     :kontor.custody.period/closed-at (now)}]))

;; ============================================================================
;; The unit card: the audit printout and the client's tracking view
;; ============================================================================

(defn unit-card
  "Everything that happened to a custody unit, in order — its lines, and
   status changes on it or an ancestor — with its flags and stock now. This is the per-entry custody record a customs audit asks for,
   and what a client's tracking page shows."
  [db unit]
  (let [u (d/entity db [:kontor.custody.unit/id unit])
        ue (:db/id u)
        line-events (d/q '[:find [?e ...] :in $ ?u
                           :where [?p :kontor.custody.position/unit ?u]
                           [?l :kontor.custody.line/position ?p]
                           [?l :kontor.custody.line/event ?e]] db ue)
        ;; status events on the unit AND its ancestors: a hold on the
        ;; container holds the house bill, so it belongs on its card
        flag-events (d/q '[:find [?e ...] :in $ [?u ...] :where [?e :kontor.custody.event/units ?u]]
                         db (status/ancestors-and-self db ue))
        events (->> (distinct (concat line-events flag-events))
                    (map #(d/entity db %))
                    (sort-by (juxt :kontor.custody.event/time :db/id)))]
    {:unit unit
     :kind (:kontor.custody.unit/kind u)
     :depositor (get-in u [:kontor.custody.unit/depositor :kontor.partner/external-id])
     :flags (:flags (status/effective db ue (Date.)))
     :on-hand (ledger/on-hand db {:group-by [:location :condition] :where {:unit unit}})
     :events (mapv (fn [e]
                     (cond-> {:id (:kontor.custody.event/id e)
                              :time (:kontor.custody.event/time e)
                              :step (:kontor.custody.event/step e)}
                       (:kontor.custody.event/refs e) (assoc :refs (set (:kontor.custody.event/refs e)))
                       (:kontor.custody.event/flags-set e) (assoc :set (set (:kontor.custody.event/flags-set e)))
                       (:kontor.custody.event/flags-unset e) (assoc :unset (set (:kontor.custody.event/flags-unset e)))
                       (:kontor.custody.event/carrier e) (assoc :carrier (:kontor.custody.event/carrier e))
                       (:kontor.custody.event/reason e) (assoc :reason (:kontor.custody.event/reason e))
                       (:kontor.custody.event/corrects e)
                       (assoc :corrects (get-in e [:kontor.custody.event/corrects :kontor.custody.event/id]))
                       (ledger/declared-in-error? db (:db/id e)) (assoc :declared-in-error? true)
                       (:kontor.custody.event/evidence e) (assoc :evidence (set (:kontor.custody.event/evidence e)))))
                   events)}))
