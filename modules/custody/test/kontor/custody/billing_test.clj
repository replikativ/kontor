(ns kontor.custody.billing-test
  "ADR-173 §4.6: one billing month, from custody events to a sent invoice.

   November 2026, two depositors, house rates with five free storage days,
   and a cheaper storage rate for Acme from the 16th. Acme receives 30
   cartons on the 1st and ships 20 on the 10th; a carton scan on the 2nd
   is booked to the wrong house bill and corrected. Beta receives 5 on the
   2nd. Storage is measured every day; activities are rated; Acme gets an
   invoice with Ontario HST; Beta's charges are accrued as unbilled
   revenue at month end."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [kontor.custody.billing :as billing]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.ledger-test :as lt :refer [at]]
            [kontor.custody.ops :as ops]
            [kontor.document.invoice :as invoice]
            [kontor.invoice.schema :as inv-schema]
            [kontor.l10n-ca.chart :as chart]
            [kontor.l10n-ca.invoice :as ca-invoice]
            [kontor.validation :as v]))

(defn- refusal [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (or (:type (ex-data e))
             (some->> (ex-message e) (re-find #"\[:([^\]]+)\]") second keyword)))))

(def nov-1 (at 1 0))
(def dec-1 (at 31 0))

(defn- book []
  (let [conn (lt/bootstrap)]
    (v/install-invariants! conn)
    (inv-schema/install! conn)          ; invoice status-machine seeds
    (chart/install! conn)
    (d/transact conn [{:kontor.journal/code "INV" :kontor.journal/name "Sales"
                       :kontor.journal/type :sale :kontor.journal/active true}
                      {:kontor.journal/code "GEN" :kontor.journal/name "General"
                       :kontor.journal/type :general :kontor.journal/active true}])
    (ops/define-period! conn {:id "2026-11" :start nov-1 :end dec-1})
    (doseq [r [{:step :receiving :basis :handling/carton-in :measure :pieces-in}
               {:step :departing :basis :handling/carton-out :measure :pieces-out}
               {:step :storage-day :basis :storage/carton-day :measure :pieces}]]
      (billing/define-rule! conn r))
    (doseq [r [{:basis :handling/carton-in :price 1.50M :valid-from nov-1}
               {:basis :handling/carton-out :price 1.50M :valid-from nov-1}
               {:basis :storage/carton-day :price 0.10M :valid-from nov-1 :free-days 5}
               {:depositor "D-ACME" :basis :storage/carton-day :price 0.08M :valid-from (at 16 0)
                :free-days 5}]]
      (billing/define-rate! conn r))
    conn))

(defn- account-sum [db code]
  (reduce + 0M (d/q '[:find [?amt ...] :with ?p :in $ ?c
                      :where [?a :kontor.account/code ?c]
                      [?p :kontor.posting/account ?a]
                      [?p :kontor.posting/amount ?amt]]
                    db code)))

(defn- path-sum [db path]
  (reduce + 0M (d/q '[:find [?amt ...] :with ?p :in $ ?path
                      :where [?a :kontor.account/path ?path]
                      [?p :kontor.posting/account ?a]
                      [?p :kontor.posting/amount ?amt]]
                    db path)))

(defn- store-days! [conn from-day to-day]
  (doseq [day (range from-day (inc to-day))]
    (billing/record-storage! conn (at day 0))))

(deftest one-billing-month
  (let [conn (book)
        out (ledger/virtual :outside-out)]
    (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 1 9)})
    (let [wrong (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 5 :time (at 2 9)})]
      (testing "capture: the receipt is billed in its own transaction"
        (is (= #{["D-ACME|handling/carton-in" 30M] ["D-ACME|handling/carton-in" 5M]}
               (set (map (fn [[id q]] [(subs id 0 (.indexOf ^String id "|" 7)) q])
                         (d/q '[:find ?id ?q :where [?a :kontor.custody.activity/id ?id]
                                [?a :kontor.custody.activity/qty ?q]]
                              (d/db conn)))))))
      ;; storage was measured for the first days before anyone noticed
      (store-days! conn 1 3)
      (is (= 35M (:kontor.custody.activity/qty
                  (d/entity (d/db conn) [:kontor.custody.activity/id
                                         "D-ACME|storage/carton-day|2026-11-02|HB-1"]))))
      (ops/declare-error! conn (:event-id wrong)
                          {:time (at 3 10)
                           :corrective [(ops/receive-event (d/db conn) {:unit "HB-2" :to lt/a01 :good 5
                                                                        :time (at 2 9)})]})
      (testing "the wrong scan's activity is voided; the right one is captured"
        (is (some? (:kontor.custody.activity/voided-by
                    (d/entity (d/db conn) [:kontor.custody.activity/id
                                           (str "D-ACME|handling/carton-in|" (:event-id wrong) "|HB-1")]))))))
    (ledger/record-event! conn (lt/move :departing (at 10 12) "HB-1" 20 lt/a01 out))

    (testing "before the storage run, the month has gaps"
      (is (seq (:storage-gaps (billing/leakage (d/db conn) {:from nov-1 :to dec-1})))))
    (store-days! conn 1 30)
    (is (= 30M (:kontor.custody.activity/qty
                (d/entity (d/db conn) [:kontor.custody.activity/id
                                       "D-ACME|storage/carton-day|2026-11-02|HB-1"])))
        "re-measuring the day after the correction")

    (let [rated (billing/rate! conn {:from nov-1 :to dec-1})]
      (is (= [] (:unrated rated)))
      (is (= [] (:deltas rated))))

    (testing "free days, then the house rate, then Acme's own rate from the 16th"
      (let [charge #(d/entity (d/db conn) [:kontor.custody.charge/id
                                           (str "D-ACME|storage/carton-day|2026-11-" % "|HB-1")])]
        (is (:kontor.custody.charge/free? (charge "05")))
        (is (= 3.00M (:kontor.custody.charge/amount (charge "06"))))
        (is (= 1.00M (:kontor.custody.charge/amount (charge "15"))))
        (is (= 0.80M (:kontor.custody.charge/amount (charge "16"))))))

    (testing "nothing has leaked except what is not invoiced yet"
      (let [l (billing/leakage (d/db conn) {:from nov-1 :to dec-1})]
        (is (= {:unrated [] :uncaptured [] :storage-gaps [] :credit-needed []}
               (dissoc l :uninvoiced)))
        (is (seq (:uninvoiced l)))))

    (let [{:keys [invoice-eid charges]}
          (billing/draft-invoice! conn {:depositor "D-ACME" :period "2026-11" :invoice-id "WH-2026-11-ACME"
                                        :issue-date dec-1 :vat-rate 13M})
          inv (d/pull (d/db conn) [:kontor.invoice/status :kontor.invoice/total-net
                                   {:kontor.invoice/lines [:kontor.invoice-line/name
                                                           :kontor.invoice-line/quantity
                                                           :kontor.invoice-line/unit-price]}]
                      invoice-eid)]
      (testing "a draft: 30 in, 20 out, 180 carton-days at 0.10 and 150 at 0.08"
        (is (= :draft (:kontor.invoice/status inv)))
        (is (= 105.00M (:kontor.invoice/total-net inv)))
        (is (= #{["handling/carton-in" 30M 1.50M] ["handling/carton-out" 20M 1.50M]
                 ["storage/carton-day" 180M 0.10M] ["storage/carton-day" 150M 0.08M]}
               (set (map (juxt :kontor.invoice-line/name :kontor.invoice-line/quantity
                               :kontor.invoice-line/unit-price)
                         (:kontor.invoice/lines inv)))))
        (is (pos? charges)))

      (testing "a person sends it; Ontario HST is posted"
        (invoice/send! conn invoice-eid (ca-invoice/posting-builder {:ship-to-province :ON}))
        (let [db (d/db conn)]
          (is (= 118.65M (account-sum db "1100")))
          (is (= -105.00M (account-sum db "4000")))
          (is (= -13.65M (account-sum db "2310")))))

      (testing "billing twice is impossible: nothing of Acme's is left"
        (is (nil? (billing/draft-invoice! conn {:depositor "D-ACME" :period "2026-11"
                                                :invoice-id "WH-2026-11-ACME-2" :issue-date dec-1})))))

    (testing "Beta's charges are accrued at month end and reversed on the 1st"
      (let [{:keys [posted]} (billing/accrue-unbilled! conn {:period "2026-11"
                                                             :journal [:kontor.journal/code "GEN"]})
            db (d/db conn)]
        (is (= 4 (count posted)) "handling and storage, each with its reversal")
        (is (= 0M (path-sum db "Assets:Unbilled-Receivables:Warehousing")) "net of the reversal")
        (is (= 19.50M (reduce + 0M (d/q '[:find [?amt ...] :with ?p
                                          :where [?a :kontor.account/path "Assets:Unbilled-Receivables:Warehousing"]
                                          [?p :kontor.posting/account ?a]
                                          [?p :kontor.posting/amount ?amt]
                                          [(> ?amt 0M)]]
                                        db))))
        (is (= {:posted []}
               (select-keys (billing/accrue-unbilled! conn {:period "2026-11"
                                                            :journal [:kontor.journal/code "GEN"]})
                            [:posted]))
            "idempotent")))

    (testing "once the period is closed, its storage cannot be re-measured"
      (ops/close-period! conn "2026-11")
      (is (= ::billing/period-closed (refusal #(billing/record-storage! conn (at 20 0))))))))

(deftest a-billable-event-without-its-trace-is-found
  (let [conn (book)]
    ;; a receipt recorded before the receiving rule existed
    (d/transact conn [[:db/retractEntity [:kontor.custody.rule/id "receiving|handling/carton-in"]]])
    (let [r (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 1 9)})]
      (billing/define-rule! conn {:step :receiving :basis :handling/carton-in :measure :pieces-in :facility "SHED"})
      (is (empty? (:uncaptured (billing/leakage (d/db conn) {:from nov-1 :to dec-1}))))
      (billing/define-rule! conn {:step :receiving :basis :handling/carton-in :measure :pieces-in :facility "DC"})
      (is (= [(str (:event-id r))]
             (:uncaptured (billing/leakage (d/db conn) {:from nov-1 :to dec-1}))))
      (is (= ::billing/reason-required (refusal #(billing/waive! conn {:event (:event-id r)}))))
      (billing/waive! conn {:event (:event-id r) :reason "goodwill: first month" :actor "ops-lead"})
      (is (= [] (:uncaptured (billing/leakage (d/db conn) {:from nov-1 :to dec-1})))))))

(deftest no-rate-is-not-a-zero-rate
  (let [conn (book)]
    (billing/define-rule! conn {:step :departing :basis :handling/carton-out-express :measure :pieces-out})
    (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 1 9)})
    (ledger/record-event! conn (lt/move :departing (at 2 9) "HB-1" 5 lt/a01 (ledger/virtual :outside-out)))
    (let [{:keys [unrated]} (billing/rate! conn {:from nov-1 :to dec-1})]
      (is (= 1 (count unrated)))
      (is (re-find #"carton-out-express" (first unrated))))))

(deftest rules-are-scoped-to-a-facility
  (testing "a customs shed bills cartons, a DC bills pallets; neither bills the other's stock"
    (let [conn (book)]
      (d/transact conn [[:db/retractEntity [:kontor.custody.rule/id "receiving|handling/carton-in"]]
                        [:db/retractEntity [:kontor.custody.rule/id "storage-day|storage/carton-day"]]])
      (d/transact conn [{:db/id "shed" :kontor.facility/code "SHED" :kontor.facility/name "Shed"
                         :kontor.facility/type :warehouse}
                        {:kontor.facility-location/facility "shed" :kontor.facility-location/seq-id "S-01"
                         :kontor.facility-location/type :bulk}])
      (doseq [r [{:step :receiving :basis :handling/carton-in :measure :pieces-in :facility "SHED"}
                 {:step :receiving :basis :handling/pallet-in :measure :hus-in :facility "DC"}
                 {:step :storage-day :basis :storage/carton-day :measure :pieces :facility "SHED"}
                 {:step :storage-day :basis :storage/pallet-day :measure :hus :facility "DC"}]]
        (billing/define-rule! conn r))
      (ops/define-hu! conn {:id "P-1" :type :pallet})
      (ops/define-hu! conn {:id "P-2" :type :pallet})
      (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 12 :hu "P-1" :time (at 1 9)})
      (let [receipt #(ops/receive-event (d/db conn) %)
            mixed (receipt {:unit "HB-1" :to lt/a01 :good 12 :hu "P-2" :time (at 1 9)})
            shed-lines (mapcat (comp :lines receipt)
                               [{:unit "HB-1" :to ["SHED" "S-01"] :good 3}
                                {:unit "HB-2" :to ["SHED" "S-01"] :good 5}])]
        (ledger/record-event! conn (update mixed :lines into shed-lines)))
      (billing/define-rule! conn {:step :departing :basis :handling/shed-out :measure :pieces-out
                                  :facility "SHED"})
      (let [departure #(lt/move :departing (at 1 12) "HB-1" %1 %2 (ledger/virtual :outside-out))
            dc (update-in (departure 2 lt/a01) [:lines 0 :position] assoc :hu "P-1")
            shed (departure 1 ["SHED" "S-01"])]
        (ledger/record-event! conn (update dc :lines into (:lines shed))))
      (billing/record-storage! conn (at 2 0))
      (is (= #{["D-ACME" :handling/pallet-in 1M] ["D-BETA" :handling/carton-in 5M]
               ["D-ACME" :handling/carton-out 3M] ["D-ACME" :handling/shed-out 1M]
               ["D-ACME" :handling/carton-in 3M] ["D-ACME" :storage/carton-day 2M]
               ["D-ACME" :storage/pallet-day 2M] ["D-BETA" :storage/carton-day 5M]}
             (set (d/q '[:find ?dep ?b ?q
                         :where [?a :kontor.custody.activity/basis ?b]
                         [?a :kontor.custody.activity/qty ?q]
                         [?a :kontor.custody.activity/depositor ?d]
                         [?d :kontor.partner/external-id ?dep]]
                       (d/db conn))))
          "each pallet receipt is one pallet-in; two pallets stored; Beta's cartons in the shed"))))

(deftest concurrent-drafts-claim-each-charge-once
  (let [conn (book)
        ready (java.util.concurrent.CyclicBarrier. 2)
        submit v/transact-with-validation
        draft (fn [id]
                (try (billing/draft-invoice! conn {:depositor "D-ACME" :period "2026-11"
                                                  :invoice-id id :issue-date dec-1})
                     (catch Exception e
                       (if (re-find #"charges-changed" (ex-message e)) :conflict (throw e)))))]
    (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 2 :time (at 1 9)})
    (billing/rate! conn {:from nov-1 :to dec-1})
    ;; Both callers have selected the same charges before either can commit.
    (let [results (with-redefs [v/transact-with-validation
                                (fn [c tx]
                                  (.await ready 30 java.util.concurrent.TimeUnit/SECONDS)
                                  (submit c tx))]
                    (mapv deref (mapv #(future (draft %)) ["DRAFT-A" "DRAFT-B"])))
          db (d/db conn)]
      (is (= 1 (count (filter map? results))))
      (is (= 1 (count (filter #{:conflict} results))))
      (is (= 1 (count (d/q '[:find ?i :where [?i :kontor.invoice/external-id]] db))))
      (is (= 1 (count (d/q '[:find ?c ?l :where [?c :kontor.custody.charge/invoice-line ?l]] db))))
      (is (nil? (draft "RETRY"))))))
