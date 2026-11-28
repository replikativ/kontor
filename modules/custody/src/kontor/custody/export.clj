(ns kontor.custody.export
  "What a depositor can take away (ADR-173 §4.5): a stock snapshot shaped
   like an X12 846 inventory advice, CSV, and its custody events as an
   EPCIS 2.0 JSON-LD document — the open standard, so the depositor's
   history is never locked into this system.

   Isolation (invariant 10): every export takes a depositor and reads only
   that depositor's lines. An event that touches two depositors (an
   ownership transfer) shows each only its own side.

   Identifiers are kontor-scoped URNs (`urn:x-kontor:unit:HB-1`,
   `urn:x-kontor:loc:DC:A-01`). Real deployments map units to GS1 keys
   (SSCC, GIAI) or the CCN, and locations to GLNs."
  (:require [clojure.data.csv :as csv]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [datahike.api :as d]
            [kontor.custody.ledger :as ledger])
  (:import [java.io StringWriter]
           [java.math BigDecimal]
           [java.time Instant]
           [java.util Date]))

(defn- iso [^Date t] (str (Instant/ofEpochMilli (.getTime t))))

(defn- open-allocations
  "{[unit item lot condition] qty} allocated and not yet picked, for `depositor`."
  [db depositor]
  (->> (d/q '[:find ?uid ?p ?q ?a
              :in $ ?dep
              :where
              [?de :kontor.partner/external-id ?dep]
              [?pos :kontor.custody.position/depositor ?de]
              [?a :kontor.custody.allocation/position ?pos]
              [?a :kontor.custody.allocation/qty ?q]
              (not [?a :kontor.custody.allocation/closed-by _])
              [?pos :kontor.custody.position/unit ?u]
              [?u :kontor.custody.unit/id ?uid]
              [?pos :kontor.custody.position/key ?p]]
            db depositor)
       (reduce (fn [m [uid _ q _]] (update m uid (fnil + 0M) q)) {})))

(defn stock-snapshot
  "846-shaped inventory advice for `depositor` as of valid time `as-of`:
   one row per unit × item × lot × condition, with on-hand and allocated."
  [db depositor ^Date as-of]
  (let [allocated (open-allocations db depositor)
        rows (ledger/on-hand db {:as-of-valid as-of :where {:depositor depositor}
                                 :group-by [:unit :item :lot :condition]})]
    {:transaction-set "846"
     :depositor depositor
     :as-of as-of
     :items (vec (for [[{:keys [unit item lot condition]} qty] (sort-by (comp (juxt :unit :condition) key) rows)]
                   {:unit unit :item item :lot lot :condition condition :on-hand qty
                    :allocated (if (= :good condition) (get allocated unit 0M) 0M)}))}))

(defn csv
  "`rows` (maps) as CSV text with the `columns` as header."
  [columns rows]
  (let [w (StringWriter.)]
    (csv/write-csv w (cons (map name columns)
                           (for [r rows]
                             (map (fn [c] (let [v (get r c)]
                                            (cond (nil? v) ""
                                                  (keyword? v) (name v)
                                                  (inst? v) (iso v)
                                                  :else (str v))))
                                  columns))))
    (str w)))

;; ============================================================================
;; EPCIS 2.0
;; ============================================================================

(def ^:private cbv-steps
  #{:receiving :departing :storing :picking :packing :holding :arriving :shipping
    :loading :unloading :inspecting :stock-taking :cycle-counting})

(defn- biz-step [step]
  (if (cbv-steps step)
    (str/replace (name step) "-" "_")
    (str "urn:x-kontor:bizstep:" (name step))))

(defn- number
  "A quantity for JSON: a long when whole."
  [^java.math.BigDecimal n]
  (if (zero? (.signum (.remainder n BigDecimal/ONE))) (.longValue n) (.doubleValue n)))

(defn- unit-urn [u] (str "urn:x-kontor:unit:" u))
(defn- loc-urn [[f b]] (str "urn:x-kontor:loc:" f ":" b))
(defn- party-urn [p] (str "urn:x-kontor:party:" p))

(defn- event-lines
  "The event's lines on `depositor`'s positions."
  [db e depositor]
  (for [[q p] (d/q '[:find ?q ?p
                     :with ?l
                     :in $ ?e ?dep
                     :where
                     [?l :kontor.custody.line/event ?e]
                     [?l :kontor.custody.line/qty ?q]
                     [?l :kontor.custody.line/position ?p]
                     [?p :kontor.custody.position/depositor ?de]
                     [?de :kontor.partner/external-id ?dep]]
                   db e depositor)
        :let [pe (d/entity db p)
              loc (:kontor.custody.position/location pe)]]
    {:qty q
     :unit (get-in pe [:kontor.custody.position/unit :kontor.custody.unit/id])
     :location [(get-in loc [:kontor.facility-location/facility :kontor.facility/code])
                (:kontor.facility-location/seq-id loc)]
     :virtual? (= :virtual (get-in loc [:kontor.facility-location/facility :kontor.facility/type]))
     :condition (:kontor.custody.position/condition pe)}))

(defn- depositor-events
  "Event eids in `[from, to)` that touch `depositor`: a line on its stock
   or a status change on one of its units. Error declarations are not
   events of their own in EPCIS; they annotate the event they correct."
  [db depositor ^Date from ^Date to]
  (let [in-range '[[?e :kontor.custody.event/time ?t] [(<= ?from ?t)] [(< ?t ?to)]
                   (not [?e :kontor.custody.event/step :error-declaration])]]
    (distinct
     (concat
      (d/q {:find '[[?e ...]] :in '[$ ?dep ?from ?to]
            :where (into '[[?de :kontor.partner/external-id ?dep]
                           [?p :kontor.custody.position/depositor ?de]
                           [?l :kontor.custody.line/position ?p]
                           [?l :kontor.custody.line/event ?e]]
                         in-range)}
           db depositor from to)
      (d/q {:find '[[?e ...]] :in '[$ ?dep ?from ?to]
            :where (into '[[?de :kontor.partner/external-id ?dep]
                           [?u :kontor.custody.unit/depositor ?de]
                           [?e :kontor.custody.event/units ?u]]
                         in-range)}
           db depositor from to)))))

(defn- error-declaration [db e]
  (when-let [decl (ledger/declared-in-error? db e)]
    (let [de (d/entity db decl)
          correctives (d/q '[:find [?id ...]
                             :in $ ?e
                             :where
                             [?c :kontor.custody.event/corrects ?e]
                             [?c :kontor.custody.event/step ?s]
                             [(not= ?s :error-declaration)]
                             [?c :kontor.custody.event/id ?id]]
                           db e)]
      (cond-> {"declarationTime" (iso (:kontor.custody.event/time de))
               "reason" "incorrect_data"}
        (seq correctives) (assoc "correctiveEventIDs" (mapv #(str "urn:uuid:" %) (sort correctives)))))))

(defn- epcis-event [db e depositor]
  (let [ev (d/entity db e)
        step (:kontor.custody.event/step ev)
        lines (event-lines db e depositor)
        transfer? (= :transfer-ownership step)
        entering (filter #(and (:virtual? %) (neg? (:qty %)) (= (ledger/virtual :outside-in) (:location %))) lines)
        leaving (filter #(and (:virtual? %) (pos? (:qty %))
                              (#{(ledger/virtual :outside-out) (ledger/virtual :loss)} (:location %)))
                        lines)
        placed (filter #(and (not (:virtual? %)) (pos? (:qty %))) lines)
        units (map :kontor.custody.unit/id (:kontor.custody.event/units ev))
        quantities (fn [ls f] (->> ls
                                   (group-by :unit)
                                   (map (fn [[u xs]] {"epcClass" (unit-urn u)
                                                      "quantity" (number (reduce + 0M (map (comp f :qty) xs)))}))
                                   (sort-by #(get % "epcClass"))
                                   vec))
        [action qs] (cond transfer? ["OBSERVE" (quantities (remove :virtual? lines) abs)]
                          (seq entering) ["ADD" (quantities entering -)]
                          (seq leaving) ["DELETE" (quantities leaving identity)]
                          (seq placed) ["OBSERVE" (quantities placed identity)]
                          :else ["OBSERVE" (mapv (fn [u] {"epcClass" (unit-urn u)}) (sort units))])
        refs (sort (:kontor.custody.event/refs ev))]
    (cond-> {"type" "ObjectEvent"
             "eventID" (str "urn:uuid:" (:kontor.custody.event/id ev))
             "eventTime" (iso (:kontor.custody.event/time ev))
             "eventTimeZoneOffset" "+00:00"
             "recordTime" (iso (:db/txInstant (d/entity db (:tx (first (d/datoms db :eavt e :kontor.custody.event/id))))))
             "action" action
             "bizStep" (biz-step step)
             "quantityList" qs}
      (seq placed) (assoc "bizLocation" {"id" (loc-urn (:location (first (sort-by :location placed))))})
      (:kontor.custody.event/read-point ev) (assoc "readPoint" {"id" (:kontor.custody.event/read-point ev)})
      (and (seq placed) (every? #(= :damaged (:condition %)) placed)) (assoc "disposition" "damaged")
      (seq refs) (assoc "bizTransactionList"
                        (mapv (fn [r] (let [[t v] (str/split r #":" 2)]
                                        (if v {"type" (str "urn:x-kontor:btt:" t) "bizTransaction" v}
                                            {"bizTransaction" r})))
                              refs))
      ;; each side sees only itself as the owning party it is
      (and transfer? (some (comp neg? :qty) lines))
      (assoc "sourceList" [{"type" "owning_party" "source" (party-urn depositor)}])
      (and transfer? (some (comp pos? :qty) lines))
      (assoc "destinationList" [{"type" "owning_party" "destination" (party-urn depositor)}])
      (seq (:kontor.custody.event/flags-set ev))
      (assoc "kontor:flagsSet" (mapv name (sort (:kontor.custody.event/flags-set ev))))
      (seq (:kontor.custody.event/flags-unset ev))
      (assoc "kontor:flagsUnset" (mapv name (sort (:kontor.custody.event/flags-unset ev))))
      (ledger/declared-in-error? db e) (assoc "errorDeclaration" (error-declaration db e)))))

(defn epcis-document
  "`depositor`'s custody events in `[from, to)` as an EPCIS 2.0 document
   (a JSON-ready map), in event-time order."
  [db depositor {:keys [from to]}]
  {"@context" ["https://ref.gs1.org/standards/epcis/epcis-context.jsonld"
               {"kontor" "urn:x-kontor:"}]
   "type" "EPCISDocument"
   "schemaVersion" "2.0"
   "creationDate" (iso (Date.))
   "epcisBody" {"eventList" (->> (depositor-events db depositor from to)
                                 (map #(epcis-event db % depositor))
                                 (sort-by (juxt #(get % "eventTime") #(get % "eventID")))
                                 vec)}})

(defn epcis-json
  "`epcis-document` as JSON text."
  [db depositor opts]
  (json/write-str (epcis-document db depositor opts)))
