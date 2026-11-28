(ns kontor.custody.status
  "Status flags on custody units and the rules that read them (ADR-173 §6).

   A flag is set and unset by events (`:units` + `:flags-set` /
   `:flags-unset`), never edited; a unit's flags at a time are the fold of
   its events up to that time. A unit also inherits its ancestors' flags: a
   hold on a container holds every house bill in it.

   Flags the module knows:
     :in-bond         under customs control since arrival
     :released        release evidence received (only via :release-evidence)
     :exam            customs examination
     :ogd-hold        another government department's hold
     :depositor-hold  the client asked us to hold
     :lien            held for non-payment

   The release gate (checked in the single writer, so no path can skip it):
   goods may leave custody — any line onto the virtual `outside-out`
   location — only if
     - no hold flag is active on the unit or an ancestor, and
     - if the unit (or an ancestor) was ever in bond, it or an ancestor has
       release evidence.
   Release evidence is an event of step `:release-evidence`, carrying no
   lines, that cites at least one message reference of a configured kind
   (default \"rns\" and \"release-notice\": a customs gateway message id). A
   paper notice handed over at the gate is not one."
  (:require [clojure.string :as str]
            [datahike.api :as d])
  (:import [java.util Date]))

(def hold-flags #{:exam :ogd-hold :depositor-hold :lien})

(def release-ref-kinds
  "Reference kinds accepted as release evidence: messages from the customs
   gateway, identified by their message id."
  #{"rns" "release-notice"})

(defn- refuse [type msg data]
  (throw (ex-info (str "[" type "] " msg) (assoc data :type type))))

(defn ancestors-and-self
  "The unit eid followed by its parent chain."
  [db unit-eid]
  (loop [e unit-eid acc [] seen #{}]
    (if (or (nil? e) (seen e))
      acc
      (recur (:db/id (:kontor.custody.unit/parent (d/entity db e))) (conj acc e) (conj seen e)))))

(defn- unit-events
  "[[time event-eid flags-set flags-unset] …] for events naming `unit-eid`,
   at or before `t`, in valid-time order (ties by recording order)."
  [db unit-eid ^Date t]
  (->> (d/q '[:find ?e ?t
              :in $ ?u ?cut
              :where
              [?e :kontor.custody.event/units ?u]
              [?e :kontor.custody.event/time ?t]
              [(<= ?t ?cut)]
              ;; an event declared in error never happened
              (not-join [?e]
                [?d :kontor.custody.event/corrects ?e]
                [?d :kontor.custody.event/step :error-declaration])]
            db unit-eid t)
       (sort-by (fn [[e t]] [(.getTime ^Date t) e]))
       (map (fn [[e t]]
              (let [ent (d/entity db e)]
                [t e (set (:kontor.custody.event/flags-set ent))
                 (set (:kontor.custody.event/flags-unset ent))])))))

(defn own-flags
  "Flags set directly on `unit-eid` as of valid time `t`, plus the set of
   every flag that was ever set on it by then (`:ever`)."
  [db unit-eid t]
  (reduce (fn [{:keys [now ever]} [_ _ set unset]]
            {:now (into (apply disj now unset) set)
             :ever (into ever set)})
          {:now #{} :ever #{}}
          (unit-events db unit-eid t)))

(defn effective
  "{:flags now (own ∪ ancestors), :ever ever-set across the chain}."
  [db unit-eid t]
  (reduce (fn [acc u]
            (let [{:keys [now ever]} (own-flags db u t)]
              (-> acc (update :flags into now) (update :ever into ever))))
          {:flags #{} :ever #{}}
          (ancestors-and-self db unit-eid)))

(defn releasable?
  "{:ok? bool :reason …} — may goods of `unit-eid` leave custody at `t`?"
  [db unit-eid t]
  (let [{:keys [flags ever]} (effective db unit-eid t)
        holds (seq (filter hold-flags flags))]
    (cond
      holds {:ok? false :reason :on-hold :holds (set holds)}
      (and (ever :in-bond) (not (flags :released))) {:ok? false :reason :not-released}
      :else {:ok? true})))

(defn in-bond?
  "Under customs control at `t`: in bond (on itself or an ancestor) and not yet released."
  [db unit-eid t]
  (let [{:keys [flags]} (effective db unit-eid t)]
    (and (contains? flags :in-bond) (not (contains? flags :released)))))

(defn arrival
  "When a unit's clocks start (free storage time, the customs storage
   limit): its own or an ancestor's arrival event, else its first line."
  ^Date [db unit-eid]
  (or (d/q '[:find (min ?t) .
             :in $ [?u ...]
             :where
             [?e :kontor.custody.event/units ?u]
             [?e :kontor.custody.event/step :arriving]
             [?e :kontor.custody.event/time ?t]
             (not-join [?e]
               [?d :kontor.custody.event/corrects ?e]
               [?d :kontor.custody.event/step :error-declaration])]
           db (ancestors-and-self db unit-eid))
      (d/q '[:find (min ?t) .
             :in $ ?u
             :where
             [?p :kontor.custody.position/unit ?u]
             [?l :kontor.custody.line/position ?p]
             [?l :kontor.custody.line/time ?t]]
           db unit-eid)))

;; ============================================================================
;; Checks called by the single writer
;; ============================================================================

(defn check-flag-changes!
  "Who may change which flag. :released only through :release-evidence with
   a gateway message reference; release evidence moves no goods."
  [{:keys [step refs lines flags-set units]}]
  (when (and (contains? (set flags-set) :released) (not= :release-evidence step))
    (refuse ::release-without-evidence ":released can only be set by a :release-evidence event"
            {:step step}))
  (when (= :release-evidence step)
    (when (seq lines)
      (refuse ::release-without-evidence "Release evidence moves no goods" {}))
    (when (empty? units)
      (refuse ::release-without-evidence "Release evidence must name the released units" {}))
    (when-not (some #(release-ref-kinds (first (str/split % #":" 2))) refs)
      (refuse ::release-without-evidence
              "Release evidence must cite a customs gateway message (rns:… or release-notice:…)"
              {:refs refs :accepted release-ref-kinds}))))

(defn check-release-gate!
  "Every line leaving custody (onto `outside-out-eid`) must pass `releasable?`."
  [db time resolved outside-out-eid]
  (doseq [{:keys [qty location-eid unit-eid key]} resolved
          :when (and (= location-eid outside-out-eid) (pos? qty))]
    (let [{:keys [ok?] :as verdict} (releasable? db unit-eid time)]
      (when-not ok?
        (refuse ::release-gate "Goods may not leave custody" (merge {:position key} verdict))))))

(defn check-segregation!
  "In-bond goods only into bins zoned :in-bond or :exam. A bin with no zone
   is domestic."
  [db time resolved]
  (doseq [{:keys [qty location-eid unit-eid key physical?]} resolved
          :when (and physical? (pos? qty) (in-bond? db unit-eid time))]
    (let [zones (set (:kontor.custody.zone/kinds (d/entity db location-eid)))]
      (when-not (some #{:in-bond :exam} zones)
        (refuse ::segregation "In-bond goods may only be stored in an in-bond or exam zone"
                {:position key :zones zones})))))
