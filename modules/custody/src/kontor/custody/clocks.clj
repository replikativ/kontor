(ns kontor.custody.clocks
  "Storage-limit clocks for goods under customs control, and the list of
   goods still held when a limit runs out (ADR-173 §4.5).

   CBSA (D4-1-4 ¶102–109, D4-1-5 ¶38–40; reissued 2026, check paragraph
   numbers before relying on them): goods may stay 40 days from reporting,
   4 for perishables, 14 for nuclear items; firearms, weapons, tobacco and
   vaping products are forfeited after 14 days, spirits after 21. On the
   first business day after a limit expires the operator gives CBSA a list
   of the goods still held: importer name and address, quantity and
   description, date of arrival, cargo control number. A late or missing
   list is penalised per shipment (C063), so the list is a query over the
   ledger, not a spreadsheet.

   A clock runs for every unit holding stock while it is in bond and not
   released, from its (or an ancestor's) arrival. The commodity class is
   the unit's or its nearest ancestor's `:kontor.custody.unit/commodity-class`.
   Business days skip Saturday and Sunday only; public holidays are not
   modelled yet."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.status :as status])
  (:import [java.time DayOfWeek Instant LocalDate ZoneOffset]
           [java.util Date]))

(def limits
  "Commodity class → [days, what happens after]."
  {:general    [40 :safe-keeping]
   :perishable [4 :safe-keeping]
   :nuclear    [14 :safe-keeping]
   :restricted [14 :forfeiture]
   :spirits    [21 :forfeiture]})

(defn- local-date ^LocalDate [^Date t]
  (.toLocalDate (.atOffset (Instant/ofEpochMilli (.getTime t)) ZoneOffset/UTC)))

(defn next-business-day
  "The first Monday–Friday strictly after `d`."
  ^LocalDate [^LocalDate d]
  (loop [d (.plusDays d 1)]
    (if (#{DayOfWeek/SATURDAY DayOfWeek/SUNDAY} (.getDayOfWeek d))
      (recur (.plusDays d 1))
      d)))

(defn- commodity-class [db unit-eid]
  (or (some #(:kontor.custody.unit/commodity-class (d/entity db %))
            (status/ancestors-and-self db unit-eid))
      :general))

(defn- ccn
  "The cargo control number: the nearest unit (self or ancestor) of kind
   :ccn, else a `ccn:` document reference."
  [db unit-eid]
  (let [chain (map #(d/entity db %) (status/ancestors-and-self db unit-eid))]
    (or (some #(when (= :ccn (:kontor.custody.unit/kind %)) (:kontor.custody.unit/id %)) chain)
        (some (fn [u] (some #(when (str/starts-with? % "ccn:") (subs % 4))
                            (:kontor.custody.unit/refs u)))
              chain))))

(defn- importer
  "Name and postal address of the unit's consignee (self or ancestor)."
  [db unit-eid]
  (when-let [p (some #(:kontor.custody.unit/consignee (d/entity db %))
                     (status/ancestors-and-self db unit-eid))]
    {:name (:kontor.partner/name p)
     :address (some->> (d/q '[:find (pull ?a [:kontor.postal-address/address1 :kontor.postal-address/city
                                              :kontor.postal-address/region :kontor.postal-address/postal-code])
                              :in $ ?p
                              :where
                              [?pcm :kontor.partner-contact-mech/partner ?p]
                              [?pcm :kontor.partner-contact-mech/contact-mech ?cm]
                              [?a :kontor.postal-address/contact-mech ?cm]]
                            db (:db/id p))
                       ffirst
                       ((juxt :kontor.postal-address/address1 :kontor.postal-address/city
                              :kontor.postal-address/region :kontor.postal-address/postal-code))
                       (keep identity)
                       (map str)
                       (str/join ", "))}))

(defn clocks
  "Every running clock as of `as-of`, soonest first:
   `{:unit :ccn :depositor :class :limit-days :after :arrived :expires-on
     :report-due :days-left :status (:ok | :due-soon | :expired) :qty}`.
   `:warn-days` (default 5) decides :due-soon."
  ([db as-of] (clocks db as-of {}))
  ([db ^Date as-of {:keys [warn-days] :or {warn-days 5}}]
   (let [today (local-date as-of)
         stock (ledger/on-hand db {:as-of-valid as-of :group-by [:depositor :unit]})]
     (->> (for [[{:keys [depositor unit]} qty] stock
                :let [ue (:db/id (d/entity db [:kontor.custody.unit/id unit]))]
                :when (status/in-bond? db ue as-of)
                :let [arrived (status/arrival db ue)
                      class (commodity-class db ue)
                      [days after] (limits class)
                      expires (.plusDays (local-date arrived) days)
                      left (- (.toEpochDay expires) (.toEpochDay today))]]
            {:unit unit
             :ccn (ccn db ue)
             :depositor depositor
             :class class
             :limit-days days
             :after after
             :arrived arrived
             :expires-on expires
             :report-due (next-business-day expires)
             :days-left left
             :status (cond (neg? left) :expired (<= left warn-days) :due-soon :else :ok)
             :qty qty})
          (sort-by (juxt :days-left :unit))
          vec))))

(defn unclaimed-list
  "The list due to CBSA on `report-date`: goods still held whose limit
   expired and whose report day has come (D4-1-5 ¶40 fields). Rows:
   `{:ccn :importer {:name :address} :qty :description :arrived :unit
     :expires-on :after}`."
  [db ^Date report-date]
  (let [day (local-date report-date)
        end-of-day (Date. (+ (* 86400000 (.toEpochDay day)) 86399999))]
    (vec (for [{:keys [unit report-due] :as c} (clocks db end-of-day)
               :when (not (.isAfter ^LocalDate report-due day))
               :let [ue (:db/id (d/entity db [:kontor.custody.unit/id unit]))
                     u (d/entity db ue)]]
           (merge (select-keys c [:ccn :qty :arrived :unit :expires-on :after])
                  {:importer (importer db ue)
                   :description (:kontor.custody.unit/description u)})))))
