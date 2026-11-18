(ns kontor.custody.corrections-test
  "ADR-173: how a custody book is corrected without being edited.

   - A wrong scan is declared in error (EPCIS error declaration). Its lines
     are reversed at its own valid time, so stock reads as if it never
     happened; the tx-time axis still shows what the book believed.
   - A count is of whole bins, frozen at its valid time, and books each
     variance to :loss or :found inside the transaction.
   - A closed billing period takes nothing new; a late fact is a
     compensating event dated now that names the time it is about."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.ledger-test :as lt :refer [at]]
            [kontor.custody.ops :as ops]))

(defn- refusal [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (or (:type (ex-data e))
             (some->> (ex-message e) (re-find #"\[:([^\]]+)\]") second keyword)))))

(defn- on-hand-by-unit [db & [opts]]
  (ledger/on-hand db (merge {:group-by [:unit :location]} opts)))

(deftest a-wrong-scan-is-declared-in-error
  (let [conn (lt/bootstrap)
        ;; the clerk scanned Beta's five cartons as Acme's house bill
        wrong (ops/receive! conn {:unit "HB-1" :to lt/dock :good 5 :time (at 0 9)})
        before-correction (d/db conn)
        right (ops/receive-event (d/db conn) {:unit "HB-2" :to lt/dock :good 5 :time (at 0 9)})]
    (is (= :recorded (:status (ops/declare-error! conn (:event-id wrong)
                                                   {:time (at 0 15) :corrective [right]
                                                    :note "scanned HB-1 label on HB-2 cartons"}))))

    (testing "stock reads as if the wrong scan never happened, at every valid time"
      (is (= {{:unit "HB-2" :location lt/dock} 5M} (on-hand-by-unit (d/db conn))))
      (is (= {{:unit "HB-2" :location lt/dock} 5M}
             (on-hand-by-unit (d/db conn) {:as-of-valid (at 0 10)}))))

    (testing "what the book believed before the correction is still there"
      (is (= {{:unit "HB-1" :location lt/dock} 5M} (on-hand-by-unit before-correction))))

    (testing "the unit card shows the scan, marked, and the declaration"
      (let [events (:events (ops/unit-card (d/db conn) "HB-1"))]
        (is (= [[:receiving true] [:error-declaration nil]]
               (mapv (juxt :step :declared-in-error?) events)))
        (is (= (:event-id wrong) (:corrects (second events))))))

    (testing "the corrective event cites the erroneous one"
      (is (= [(:event-id wrong)]
             (mapv :corrects (filter #(= :receiving (:step %))
                                     (:events (ops/unit-card (d/db conn) "HB-2")))))))

    (testing "once only, and a declaration is not itself declared in error"
      (is (= ::ledger/already-corrected
             (refusal #(ops/declare-error! conn (:event-id wrong) {:time (at 0 16)}))))
      (let [decl (:id (second (:events (ops/unit-card (d/db conn) "HB-1"))))]
        (is (= ::ledger/not-correctable
               (refusal #(ops/declare-error! conn decl {:time (at 0 16)}))))))))

(deftest a-correction-cannot-strand-later-events
  (let [conn (lt/bootstrap)
        receipt (ops/receive! conn {:unit "HB-1" :to lt/dock :good 30 :time (at 0 9)})
        putaway (ops/move! conn {:unit "HB-1" :from lt/dock :to lt/a01 :qty 30 :time (at 0 10)})]
    (testing "the putaway took those cartons off the dock, so the receipt alone cannot go"
      (is (= ::ledger/negative-stock
             (refusal #(ops/declare-error! conn (:event-id receipt) {:time (at 0 15)})))))
    (testing "declaring both in one transaction is fine"
      (let [decl (fn [ev] {:id (ledger/new-event-id) :step :error-declaration :time (at 0 15)
                           :corrects (:event-id ev) :reason :incorrect-data})]
        (is (= :recorded (:status (ledger/record-events! conn [(decl putaway) (decl receipt)]))))
        (is (= {} (on-hand-by-unit (d/db conn))))))
    (testing "a corrective event must replace an event declared in error"
      (let [conn (lt/bootstrap)
            r (ops/receive! conn {:unit "HB-1" :to lt/dock :good 30 :time (at 0 9)})]
        (is (= ::ledger/not-declared
               (refusal #(ledger/record-event!
                          conn (assoc (ops/receive-event (d/db conn) {:unit "HB-1" :to lt/dock
                                                                      :good 3 :time (at 0 9)})
                                      :corrects (:event-id r))))))))))

(deftest a-status-event-declared-in-error-no-longer-counts
  (let [conn (lt/bootstrap)
        arrival (ops/arrive! conn {:units ["HB-1"] :in-bond? true :time (at 0 7)})
        out (ledger/virtual :outside-out)]
    (testing "flagged in bond in error: the dock is domestic, so the tally is refused"
      (is (= :kontor.custody.status/segregation
             (refusal #(ops/receive! conn {:unit "HB-1" :to lt/dock :good 30 :time (at 0 9)})))))
    ;; the bond flag belonged to another container
    (ops/declare-error! conn (:event-id arrival) {:time (at 0 8)})
    (is (= :recorded (:status (ops/receive! conn {:unit "HB-1" :to lt/dock :good 30 :time (at 0 9)}))))
    (is (= :recorded (:status (ledger/record-event!
                               conn (lt/move :departing (at 0 12) "HB-1" 10 lt/dock out)))))))

(deftest counts-book-variances-to-loss-and-found
  (let [conn (lt/bootstrap)]
    (ops/receive! conn {:unit "HB-1" :to lt/dock :good 30 :time (at 0 9)})
    (ops/move! conn {:unit "HB-1" :from lt/dock :to lt/a01 :qty 30 :time (at 0 10)})
    (ops/receive! conn {:unit "HB-2" :to lt/dock :good 5 :time (at 0 9)})

    (testing "a blind count sheet lists what to count, not how many"
      (is (= [{:depositor "D-ACME" :unit "HB-1" :item nil :lot nil :hu nil :condition :good}]
             (ops/count-sheet (d/db conn) lt/a01))))

    (let [c (ops/count! conn {:at lt/a01 :time (at 1 8) :actor "counter-1"
                              :counted [{:unit "HB-1" :qty 27}
                                        {:unit "HB-2" :qty 1}]})]
      (testing "three short, one of Beta's cartons found on Acme's shelf"
        (is (= [{:position "D-ACME|HB-1|∅|∅|∅|DC/A-01|good" :expected 30M :counted 27M :variance -3M}
                {:position "D-BETA|HB-2|∅|∅|∅|DC/A-01|good" :expected 0M :counted 1M :variance 1M}]
               (ops/count-figures (d/db conn) (:event-id c))))
        (is (= {{:unit "HB-1" :location (ledger/virtual :loss)} 3M
                {:unit "HB-2" :location (ledger/virtual :found)} -1M}
               (into {} (filter (comp #{(ledger/virtual :loss) (ledger/virtual :found)} :location key))
                     (on-hand-by-unit (d/db conn) {:virtual? true})))))
      (testing "a retried count with the same id is a no-op"
        (is (= :duplicate (:status (ops/count! conn {:id (:event-id c) :at lt/a01 :time (at 1 8)
                                                     :actor "counter-1"
                                                     :counted [{:unit "HB-1" :qty 27}
                                                               {:unit "HB-2" :qty 1}]})))))))
  (testing "the freeze: the count compares against the book as of its own time"
    (let [conn (lt/bootstrap)]
      (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 0 9)})
      ;; a pick after the count's time is recorded before the count is keyed in
      (ops/move! conn {:unit "HB-1" :from lt/a01 :to lt/dock :qty 10 :time (at 1 12)})
      (let [c (ops/count! conn {:at lt/a01 :time (at 1 8) :counted [{:unit "HB-1" :qty 30}]})]
        (is (= [0M] (mapv :variance (ops/count-figures (d/db conn) (:event-id c)))))
        (is (= 20M (lt/qty-at (d/db conn) "HB-1" lt/a01))))))
  (testing "an uncounted position counts as zero"
    (let [conn (lt/bootstrap)]
      (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 0 9)})
      (ops/count! conn {:at lt/a01 :time (at 1 8) :counted []})
      (is (= 0M (lt/qty-at (d/db conn) "HB-1" lt/a01))))))

(deftest a-closed-period-takes-nothing-new
  (let [conn (lt/bootstrap)
        r (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 1 9)})]
    (ops/define-period! conn {:id "2026-11" :start (at 1 0) :end (at 31 0)})
    (ops/define-period! conn {:id "2026-12" :start (at 31 0) :end (at 62 0)})
    (testing "open: a backdated move is fine"
      (is (= :recorded (:status (ops/move! conn {:unit "HB-1" :from lt/a01 :to lt/dock :qty 1
                                                 :time (at 2 9)})))))
    (ops/close-period! conn "2026-11")
    (testing "closed: no event dated inside it"
      (is (= ::ledger/period-closed
             (refusal #(ops/move! conn {:unit "HB-1" :from lt/a01 :to lt/dock :qty 1 :time (at 3 9)})))))
    (testing "closed: no error declaration reaching back into it"
      (is (= ::ledger/period-closed
             (refusal #(ops/declare-error! conn (:event-id r) {:time (at 32 9)})))))
    (testing "a late fact is a compensating event dated now, naming the time it is about"
      (is (= ::ops/reason-required
             (refusal #(ops/adjust! conn {:unit "HB-1" :at lt/a01 :qty -2 :time (at 32 9)}))))
      (is (= :recorded (:status (ops/adjust! conn {:unit "HB-1" :at lt/a01 :qty -2 :time (at 32 9)
                                                   :reason :damaged :refers-to (at 3 9)}))))
      (is (= 27M (lt/qty-at (d/db conn) "HB-1" lt/a01)))
      (is (= 29M (lt/qty-at (d/db conn) "HB-1" lt/a01 {:as-of-valid (at 31 0)}))
          "the closed period's figures do not change"))))

(deftest ownership-changes-where-the-goods-stand
  (let [conn (lt/bootstrap)]
    (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 30 :time (at 0 9)})
    (is (= ::ops/reason-required
           (refusal #(ops/transfer-ownership! conn {:unit "HB-1" :at lt/a01 :qty 10
                                                    :to-depositor "D-BETA" :time (at 1 9)}))))
    (ops/transfer-ownership! conn {:unit "HB-1" :at lt/a01 :qty 10 :to-depositor "D-BETA"
                                   :reason :sold-in-store :refs ["947:AG"] :time (at 1 9)})
    (is (= {{:depositor "D-ACME"} 20M {:depositor "D-BETA"} 10M}
           (ledger/on-hand (d/db conn) {:group-by [:depositor]})))))
