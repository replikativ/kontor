(ns kontor.custody.capture
  "Billing capture inside the custody writer (ADR-173, invariant 9).

   Capture rules are data in the book (`:kontor.custody.rule/*`): a step,
   a charge basis and a measure. When `record-event!` records an event, it
   evaluates the rules for the event's step against the event's lines and
   writes one activity per (depositor, custody unit, basis) IN THE SAME
   TRANSACTION. A billable step therefore cannot exist without its billing
   trace, whichever surface recorded it.

   Measures over an event's lines, per (depositor, unit):
     :pieces-in     pieces entering custody (taken from outside-in)
     :pieces-out    pieces leaving custody (put onto outside-out)
     :pieces-moved  pieces put onto physical locations
     :lines         physical lines put onto (pick lines)
     :events        1 when the event touches the unit
     :hus-in        handling units (pallets) put onto physical locations
     :hus-out       handling units taken off physical locations in an
                    event that sends goods out of custody

   A rule with a `:facility` applies only to events with a physical line
   in that facility (and its storage rows only to stock there).
   Daily storage rules (step :storage-day) are measured by
   `kontor.custody.billing/record-storage!`, not here."
  (:require [datahike.api :as d]))

(def measures #{:pieces-in :pieces-out :pieces-moved :lines :events :hus-in :hus-out})

(def storage-measures
  "Measures for :storage-day rules: pieces on hand, distinct handling units
   (pallet positions), or 1 per unit with stock."
  #{:pieces :hus :units})

(defn rules
  "[[basis measure facility-or-nil] …] for `step`."
  [db step]
  (sort-by (juxt first second)
           (d/q '[:find ?basis ?measure ?fac
                  :in $ ?step
                  :where
                  [?r :kontor.custody.rule/step ?step]
                  [?r :kontor.custody.rule/basis ?basis]
                  [?r :kontor.custody.rule/measure ?measure]
                  [(get-else $ ?r :kontor.custody.rule/facility :any) ?fac]]
                db step)))

(defn location-facility
  "The facility code of a location eid."
  [db loc-eid]
  (get-in (d/entity db loc-eid) [:kontor.facility-location/facility :kontor.facility/code]))

(defn- measure [m in-eid out-eid lines]
  (case m
    :pieces-in    (reduce + 0M (for [{:keys [location-eid qty]} lines
                                     :when (and (= in-eid location-eid) (neg? qty))]
                                 (- qty)))
    :pieces-out   (reduce + 0M (for [{:keys [location-eid qty]} lines
                                     :when (and (= out-eid location-eid) (pos? qty))]
                                 qty))
    :pieces-moved (reduce + 0M (for [{:keys [physical? qty]} lines
                                     :when (and physical? (pos? qty))]
                                 qty))
    :lines        (bigdec (count (filter #(and (:physical? %) (pos? (:qty %))) lines)))
    :events       1M
    :hus-in       (bigdec (count (distinct (keep #(when (and (:physical? %) (pos? (:qty %))) (:hu-eid %))
                                                  lines))))
    :hus-out      (if (some #(and (= out-eid (:location-eid %)) (pos? (:qty %))) lines)
                    (bigdec (count (distinct (keep #(when (and (:physical? %) (neg? (:qty %))) (:hu-eid %))
                                                   lines))))
                    0M)))

(defn- scoped-pieces
  "Attribute a boundary crossing to its physical bins within one conserved
   stock identity. Signed lines do not pair an individual source and sink."
  [m in-eid out-eid facility lines]
  (let [in? (= :pieces-in m)
        boundary (measure m in-eid out-eid lines)
        endpoints (filter #(if in? (pos? (:qty %)) (neg? (:qty %))) lines)
        pieces #(reduce + 0M (map (comp abs :qty) %))
        local (pieces (filter #(= facility (:facility %)) endpoints))
        total (pieces endpoints)]
    (cond
      (or (zero? local) (zero? boundary)) 0M
      (= boundary total) local
      (= local total) boundary
      :else (throw (ex-info "Record the boundary crossing separately from the internal movement"
                            {:type ::ambiguous-facility :facility facility :measure m})))))

(defn- rule-quantity [m in-eid out-eid fac lines]
  (if (= :any fac)
    (measure m in-eid out-eid lines)
    (let [local (filter #(= fac (:facility %)) lines)]
      (cond
        (empty? local) 0M
        (#{:pieces-in :pieces-out} m)
        (reduce + 0M (map #(scoped-pieces m in-eid out-eid fac %) (vals (group-by :group lines))))
        (= :hus-out m)
        (let [departing (set (keep #(when (and (= out-eid (:location-eid %)) (pos? (:qty %)))
                                      (:group %)) lines))]
          (bigdec (count (distinct (keep #(when (and (departing (:group %)) (neg? (:qty %)))
                                            (:hu-eid %)) local)))))
        :else (measure m in-eid out-eid local)))))

(defn activities-tx
  "Activity rows for an event about to be recorded. `resolved` are its
   resolved lines; `ev-tempid` the event's tempid in the transaction."
  [db {:keys [id step time]} ev-tempid resolved in-eid out-eid]
  (let [rs (rules db step)]
    (when (seq rs)
      (for [[[dep unit] lines] (group-by (fn [{[dep unit] :group}] [dep unit]) resolved)
            [basis m fac] rs
            :let [q (rule-quantity m in-eid out-eid fac lines)]
            :when (pos? q)]
        {:kontor.custody.activity/id
         (str (:kontor.partner/external-id (d/entity db dep)) "|" (symbol basis) "|" id "|"
              (:kontor.custody.unit/id (d/entity db unit)))
         :kontor.custody.activity/depositor dep
         :kontor.custody.activity/unit unit
         :kontor.custody.activity/basis basis
         :kontor.custody.activity/qty q
         :kontor.custody.activity/day time
         :kontor.custody.activity/event ev-tempid}))))

(defn void-tx
  "An error declaration voids the activities captured from the event it
   declares in error; the corrective event captures its own."
  [db corrected-eid declaration-tempid]
  (for [a (d/q '[:find [?a ...]
                 :in $ ?e
                 :where [?a :kontor.custody.activity/event ?e]]
               db corrected-eid)]
    {:db/id a :kontor.custody.activity/voided-by declaration-tempid}))
