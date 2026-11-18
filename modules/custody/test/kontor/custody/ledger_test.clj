(ns kontor.custody.ledger-test
  "ADR-173: the custody ledger's single writer.

   Covers the invariants `record-event!` enforces (conservation,
   non-negativity across valid time, idempotent replays), the on-hand
   projection on both time axes, and the partial-release case that a
   warehouse runs every day: 30 cartons in, 20 released, 10 kept."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [datahike.api :as d]
            [kontor.core :as core]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.schema :as schema]
            [kontor.partner.schema :as partner-schema])
  (:import [java.util Date]))

;; ============================================================================
;; Fixture
;; ============================================================================

(defn at [day hour] (Date. (+ (* day 86400000) (* hour 3600000) 1793404800000)))

(defn bootstrap
  "A book with one DC (two bins), two depositors and two house bills."
  []
  (let [conn (core/create-test-db)]
    (partner-schema/install! conn)
    (schema/install! conn)
    (ledger/ensure-virtual-locations! conn)
    (d/transact conn
                [{:kontor.partner/external-id "D-ACME" :kontor.partner/name "Acme Imports"}
                 {:kontor.partner/external-id "D-BETA" :kontor.partner/name "Beta Trading"}
                 {:db/id "dc" :kontor.facility/code "DC" :kontor.facility/name "Distribution centre"
                  :kontor.facility/type :warehouse}
                 {:kontor.facility-location/facility "dc" :kontor.facility-location/seq-id "DOCK"
                  :kontor.facility-location/type :staging}
                 {:kontor.facility-location/facility "dc" :kontor.facility-location/seq-id "A-01"
                  :kontor.facility-location/type :bulk}])
    (d/transact conn
                [{:kontor.custody.unit/id "HB-1" :kontor.custody.unit/kind :house-bill
                  :kontor.custody.unit/depositor [:kontor.partner/external-id "D-ACME"]
                  :kontor.custody.unit/declared-pieces 30M}
                 {:kontor.custody.unit/id "HB-2" :kontor.custody.unit/kind :house-bill
                  :kontor.custody.unit/depositor [:kontor.partner/external-id "D-BETA"]
                  :kontor.custody.unit/declared-pieces 5M}])
    conn))

(defn pos
  ([unit location] (pos unit location {}))
  ([unit location extra]
   (merge {:depositor (if (= unit "HB-2") "D-BETA" "D-ACME") :unit unit :location location} extra)))

(defn move
  "An event moving `n` of `unit` from `from` to `to`."
  [step time unit n from to & {:as extra}]
  (merge {:id (ledger/new-event-id) :step step :time time :actor "dock-1"
          :lines [{:position (pos unit from) :qty (- n)}
                  {:position (pos unit to) :qty n}]}
         extra))

(defn qty-at [db unit location & [opts]]
  (get (ledger/on-hand db (merge {:group-by [:unit :location]} opts))
       {:unit unit :location location} 0M))

(def dock ["DC" "DOCK"])
(def a01 ["DC" "A-01"])

;; ============================================================================
;; The everyday case
;; ============================================================================

(deftest thirty-in-twenty-out-ten-kept
  (let [conn (bootstrap)]
    (ledger/record-event! conn (move :receiving (at 0 9) "HB-1" 30 (ledger/virtual :outside-in) dock
                                     :refs ["hbl:HB-1"]))
    (ledger/record-event! conn (move :storing (at 0 11) "HB-1" 30 dock a01))
    (ledger/record-event! conn (move :departing (at 3 14) "HB-1" 20 a01 (ledger/virtual :outside-out)))
    (let [db (d/db conn)]
      (is (= 10M (qty-at db "HB-1" a01)) "ten stay")
      (is (= 0M (qty-at db "HB-1" dock)))
      (testing "valid time: before the release, all thirty were on the shelf"
        (is (= 30M (qty-at db "HB-1" a01 {:as-of-valid (at 2 0)}))))
      (testing "virtual locations balance the books"
        (is (= -30M (qty-at db "HB-1" (ledger/virtual :outside-in) {:virtual? true})))
        (is (= 20M (qty-at db "HB-1" (ledger/virtual :outside-out) {:virtual? true}))))
      (testing "grouping by depositor"
        (is (= {{:depositor "D-ACME"} 10M} (ledger/on-hand db {:group-by [:depositor]})))))))

(deftest damage-is-a-stock-dimension
  (let [conn (bootstrap)]
    (ledger/record-event! conn
                          {:id (ledger/new-event-id) :step :receiving :time (at 0 9)
                           :lines [{:position (pos "HB-1" (ledger/virtual :outside-in)) :qty -30}
                                   {:position (pos "HB-1" dock) :qty 28}
                                   {:position (pos "HB-1" dock {:condition :damaged}) :qty 2}]
                           :evidence ["photo:crushed-corner"]})
    (is (= {{:condition :good} 28M {:condition :damaged} 2M}
           (ledger/on-hand (d/db conn) {:group-by [:condition]})))))

;; ============================================================================
;; Invariant refusals
;; ============================================================================

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest conservation
  (let [conn (bootstrap)]
    (testing "a receipt that creates goods from nothing is refused"
      (is (= ::ledger/unbalanced
             (refusal #(ledger/record-event! conn {:id (ledger/new-event-id) :step :receiving
                                                   :time (at 0 9)
                                                   :lines [{:position (pos "HB-1" dock) :qty 30}]})))))
    (testing "moving one depositor's goods onto another's position is refused…"
      (ledger/record-event! conn (move :receiving (at 0 9) "HB-1" 30 (ledger/virtual :outside-in) dock))
      (is (= ::ledger/unbalanced
             (refusal #(ledger/record-event!
                        conn {:id (ledger/new-event-id) :step :storing :time (at 0 10)
                              :lines [{:position (pos "HB-1" dock) :qty -5}
                                      {:position (pos "HB-1" a01 {:depositor "D-BETA"}) :qty 5}]})))))
    (testing "…unless it is an ownership transfer"
      (is (= :recorded
             (:status (ledger/record-event!
                       conn {:id (ledger/new-event-id) :step :transfer-ownership :time (at 0 10)
                             :reason :sold-in-storage
                             :lines [{:position (pos "HB-1" dock) :qty -5}
                                     {:position (pos "HB-1" dock {:depositor "D-BETA"}) :qty 5}]}))))
      (is (= {{:depositor "D-ACME"} 25M {:depositor "D-BETA"} 5M}
             (ledger/on-hand (d/db conn) {:group-by [:depositor]}))))))

(deftest non-negativity
  (let [conn (bootstrap)]
    (ledger/record-event! conn (move :receiving (at 0 9) "HB-1" 30 (ledger/virtual :outside-in) dock))
    (testing "shipping more than is there is refused"
      (is (= ::ledger/negative-stock
             (refusal #(ledger/record-event! conn (move :departing (at 1 9) "HB-1" 31 dock
                                                        (ledger/virtual :outside-out)))))))
    (testing "shipping before the goods arrived is refused"
      (is (= ::ledger/negative-stock
             (refusal #(ledger/record-event! conn (move :departing (at 0 8) "HB-1" 1 dock
                                                        (ledger/virtual :outside-out)))))))
    (testing "a backdated issue that would make a LATER state negative is refused"
      (ledger/record-event! conn (move :departing (at 2 9) "HB-1" 30 dock (ledger/virtual :outside-out)))
      (is (= ::ledger/negative-stock
             (refusal #(ledger/record-event! conn (move :departing (at 1 9) "HB-1" 1 dock
                                                        (ledger/virtual :outside-out)))))))))

(deftest idempotent-replay
  (let [conn (bootstrap)
        ev (move :receiving (at 0 9) "HB-1" 30 (ledger/virtual :outside-in) dock)]
    (is (= :recorded (:status (ledger/record-event! conn ev))))
    (is (= :duplicate (:status (ledger/record-event! conn ev))) "a retried scan is the same event")
    (is (= 30M (qty-at (d/db conn) "HB-1" dock)))
    (is (= ::ledger/conflicting-replay
           (refusal #(ledger/record-event! conn (assoc-in ev [:lines 1 :qty] 31)))))))

(deftest race-is-decided-in-the-transactor
  (testing "two pickers both pass the eager check; the transactor refuses the second"
    (let [conn (bootstrap)]
      (ledger/record-event! conn (move :receiving (at 0 9) "HB-1" 10 (ledger/virtual :outside-in) dock))
      (let [a (move :departing (at 1 9) "HB-1" 10 dock (ledger/virtual :outside-out))
            b (move :departing (at 1 9) "HB-1" 10 dock (ledger/virtual :outside-out))
            db (d/db conn)]
        ;; Both checks against the same snapshot succeed…
        (is (seq (ledger/event-tx-data db a)))
        (is (seq (ledger/event-tx-data db b)))
        ;; …but only one may land.
        (d/transact conn [[:db.fn/call ledger/apply-event a]])
        (is (thrown-with-msg? Exception #"negative-stock"
                              (d/transact conn [[:db.fn/call ledger/apply-event b]])))
        (is (= 0M (qty-at (d/db conn) "HB-1" dock)))))))

(deftest tx-time-axis
  (let [conn (bootstrap)]
    (ledger/record-event! conn (move :receiving (at 0 9) "HB-1" 30 (ledger/virtual :outside-in) dock))
    (let [before-late-entry (d/db conn)]
      (Thread/sleep 2) ; distinct tx instants for the as-of read below
      ;; Recorded later, but it happened on day 0: valid time and record time differ.
      (ledger/record-event! conn (move :storing (at 0 10) "HB-1" 30 dock a01))
      (is (= 30M (qty-at (d/db conn) "HB-1" a01 {:as-of-valid (at 0 12)})))
      (is (= 0M (qty-at before-late-entry "HB-1" a01 {:as-of-valid (at 0 12)}))
          "what the book said before the late entry is still readable"))))

;; ============================================================================
;; Property: random event streams never break conservation or go negative
;; ============================================================================

(def ^:private bins [dock a01])

(def ^:private gen-op
  (gen/one-of
   [(gen/tuple (gen/return :receive) (gen/elements ["HB-1" "HB-2"]) (gen/choose 1 20) (gen/elements bins))
    (gen/tuple (gen/return :move) (gen/elements ["HB-1" "HB-2"]) (gen/choose 1 20) (gen/elements bins))
    (gen/tuple (gen/return :ship) (gen/elements ["HB-1" "HB-2"]) (gen/choose 1 20) (gen/elements bins))]))

(defn- op->event [i [kind unit n bin]]
  (let [t (at 0 i) other (first (remove #{bin} bins))]
    (case kind
      :receive (move :receiving t unit n (ledger/virtual :outside-in) bin)
      :move    (move :storing t unit n bin other)
      :ship    (move :departing t unit n bin (ledger/virtual :outside-out)))))

(def ^:private books-kept
  (prop/for-all [ops (gen/vector gen-op 1 30)]
    (let [conn (bootstrap)]
      (doseq [[i op] (map-indexed vector ops)]
        (try (ledger/record-event! conn (op->event i op))
             (catch clojure.lang.ExceptionInfo _ nil)))
      (let [db (d/db conn)
            all (ledger/on-hand db {:group-by [:unit :location] :virtual? true})
            physical (ledger/on-hand db {:group-by [:unit :location]})]
        (and
         ;; conservation: per unit, every location including virtual sums to zero
         (every? zero? (vals (reduce (fn [m [{:keys [unit]} q]] (update m unit (fnil + 0M) q)) {} all)))
         ;; non-negativity on physical locations
         (every? (complement neg?) (vals physical)))))))

(deftest random-streams-keep-the-books
  (let [result (tc/quick-check 25 books-kept)]
    (is (:pass? result) (pr-str (select-keys result [:seed :shrunk])))))
