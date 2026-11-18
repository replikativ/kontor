(ns kontor.custody.scenario-test
  "ADR-173 end to end: a consolidated container through a customs
   sufferance warehouse.

   A container with one cargo control number and one house bill (30
   cartons) arrives in bond. The tally finds 2 damaged. The good cartons go
   to an in-bond bin. The depositor orders 20 released to a named carrier.
   The warehouse cannot let them go until the customs gateway's release
   message is recorded, and then only to that carrier. Ten stay. A later
   exam hold on the container stops the rest until it is cleared."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.ledger-test :as lt :refer [at]]
            [kontor.custody.ops :as ops]
            [kontor.custody.status :as status]))

(defn- refusal [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (or (:type (ex-data e))
             ;; refused inside the transactor: the type is in the message
             (some->> (ex-message e) (re-find #"\[:([^\]]+)\]") second keyword)))))

(defn- customs-book []
  (let [conn (lt/bootstrap)]
    (ops/define-bin! conn {:facility "DC" :seq-id "BOND-DOCK" :type :staging :zones #{:in-bond :exam}})
    (ops/define-bin! conn {:facility "DC" :seq-id "B-01" :zones #{:in-bond}})
    (ops/define-bin! conn {:facility "DC" :seq-id "B-02" :zones #{:in-bond}})
    (ops/define-bin! conn {:facility "DC" :seq-id "BOND-STG" :type :staging :zones #{:in-bond}})
    (ops/define-unit! conn {:id "CONT-1" :kind :container :depositor "D-ACME" :refs ["container:MSKU1234567"]})
    (ops/define-unit! conn {:id "CCN-1" :kind :ccn :depositor "D-ACME" :parent "CONT-1"})
    (ops/define-unit! conn {:id "HB-7" :kind :house-bill :depositor "D-ACME" :parent "CCN-1"
                            :declared-pieces 30})
    conn))

(def bond-dock ["DC" "BOND-DOCK"])
(def b01 ["DC" "B-01"])
(def b02 ["DC" "B-02"])
(def stg ["DC" "BOND-STG"])

(deftest container-through-a-sufferance-warehouse
  (let [conn (customs-book)]
    (ops/arrive! conn {:units ["CONT-1"] :in-bond? true :time (at 0 7) :refs ["ccn:CCN-1"]})

    (testing "in-bond goods cannot be tallied onto a domestic dock"
      (is (= ::status/segregation
             (refusal #(ops/receive! conn {:unit "HB-7" :to lt/dock :good 30 :time (at 0 8)})))))

    (testing "the tally: 28 good, 2 damaged, with a photo"
      (ops/receive! conn {:unit "HB-7" :to bond-dock :good 28 :damaged 2 :time (at 0 9)
                          :evidence ["photo:hb7-corner"] :actor "tally-clerk"})
      (is (= {:declared 30M :received 30M :on-hand-good 28M :on-hand-damaged 2M :over 0M :short 0M}
             (ops/receipt-status (d/db conn) "HB-7"))))

    (ops/move! conn {:unit "HB-7" :from bond-dock :to b01 :qty 28 :time (at 0 11)})

    (ops/create-order! conn {:id "O-1" :unit "HB-7" :qty 20 :carrier "CARRIER-X"})
    (ops/allocate! conn "O-1")
    (ops/pick! conn "O-1" {:to stg :time (at 1 9)})

    (testing "no release message yet: the goods may not leave"
      (is (= ::status/release-gate
             (refusal #(ops/depart! conn "O-1" {:from stg :carrier "CARRIER-X" :time (at 1 10)})))))

    (testing "a paper notice is not release evidence"
      (is (= ::status/release-without-evidence
             (refusal #(ops/release-evidence! conn {:units ["HB-7"] :ref "paper:handed-in-at-gate"
                                                    :time (at 1 11)})))))

    (ops/release-evidence! conn {:units ["HB-7"] :ref "rns:4711" :time (at 1 12)})

    (testing "released, but only to the order's carrier"
      (is (= ::ledger/wrong-carrier
             (refusal #(ops/depart! conn "O-1" {:from stg :carrier "CARRIER-Y" :time (at 1 14)})))))

    (ops/depart! conn "O-1" {:from stg :carrier "CARRIER-X" :time (at 1 14)})

    (testing "ten stay: eight good on the shelf, two damaged on the dock"
      (is (= {{:location b01 :condition :good} 8M
              {:location bond-dock :condition :damaged} 2M}
             (ledger/on-hand (d/db conn) {:group-by [:location :condition] :where {:unit "HB-7"}}))))

    (testing "an exam hold on the container stops the rest"
      (ops/create-order! conn {:id "O-2" :unit "HB-7" :qty 8 :carrier "CARRIER-X"})
      (ops/allocate! conn "O-2")
      (ops/pick! conn "O-2" {:to stg :time (at 2 9)})
      (ops/hold! conn {:units ["CONT-1"] :flag :exam :time (at 2 10)})
      (is (= ::status/release-gate
             (refusal #(ops/depart! conn "O-2" {:from stg :carrier "CARRIER-X" :time (at 2 11)}))))
      (ops/clear-hold! conn {:units ["CONT-1"] :flag :exam :time (at 2 12)})
      (is (= :recorded (:status (ops/depart! conn "O-2" {:from stg :carrier "CARRIER-X"
                                                         :time (at 2 13)})))))

    (testing "the unit card is the custody record, in order"
      (let [card (ops/unit-card (d/db conn) "HB-7")]
        (is (= [:arriving :receiving :storing :picking :release-evidence :departing
                :picking :holding :holding :departing]
               (mapv :step (:events card)))
            "the container's arrival and exam hold are on the house bill's card")
        (is (contains? (:flags card) :released))
        (is (= {{:location bond-dock :condition :damaged} 2M} (:on-hand card)))))))

(deftest allocation-cannot-promise-the-same-cartons-twice
  (let [conn (customs-book)]
    (ops/receive! conn {:unit "HB-7" :to b01 :good 28 :time (at 0 9)})
    (ops/create-order! conn {:id "O-A" :unit "HB-7" :qty 20 :carrier "C"})
    (ops/create-order! conn {:id "O-B" :unit "HB-7" :qty 20 :carrier "C"})
    (ops/allocate! conn "O-A")
    (is (= ::ops/insufficient (refusal #(ops/allocate! conn "O-B"))))
    (is (= 8M (reduce + (map :atp (ops/available (d/db conn) "HB-7")))))))

(deftest handling-units-move-whole
  (let [conn (customs-book)]
    (ops/define-hu! conn {:id "PLT-1" :type :pallet})
    (ops/receive! conn {:unit "HB-7" :to b01 :good 28 :time (at 0 9)})
    (ops/pack! conn {:unit "HB-7" :at b01 :hu "PLT-1" :qty 10 :time (at 0 10)})
    (testing "part of a pallet cannot be moved somewhere else"
      (is (= ::ledger/hu-split
             (refusal #(ops/move! conn {:unit "HB-7" :from b01 :to b02 :qty 4 :hu "PLT-1"
                                        :time (at 0 11)})))))
    (testing "the whole pallet moves in one event"
      (ops/move-hu! conn {:hu "PLT-1" :to b02 :time (at 0 12)})
      (is (= {{:hu "PLT-1" :location b02} 10M {:hu nil :location b01} 18M}
             (ledger/on-hand (d/db conn) {:group-by [:hu :location]}))))))

(deftest pallets-leave-whole
  (let [conn (lt/bootstrap)]
    (ops/define-hu! conn {:id "P-1" :type :pallet})
    (ops/define-hu! conn {:id "P-2" :type :pallet})
    (ops/receive! conn {:unit "HB-1" :to lt/dock :good 12 :hu "P-1" :time (at 0 9)})
    (ops/receive! conn {:unit "HB-1" :to lt/dock :good 10 :hu "P-2" :time (at 0 9)})
    (ops/move-hu! conn {:hu "P-1" :to lt/a01 :time (at 0 10)})
    (is (= :recorded (:status (ops/depart-hus! conn {:hus ["P-1"] :carrier "C" :time (at 1 9)}))))
    (is (= {{:hu "P-2" :location lt/dock} 10M}
           (ledger/on-hand (d/db conn) {:group-by [:hu :location]}))
        "one pallet left whole; the other stays")
    (is (= ::ops/empty-hu (refusal #(ops/depart-hus! conn {:hus ["P-1"] :carrier "C" :time (at 1 10)}))))))
