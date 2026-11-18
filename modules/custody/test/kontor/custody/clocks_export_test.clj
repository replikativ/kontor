(ns kontor.custody.clocks-export-test
  "ADR-173 §4.5: storage-limit clocks, the unclaimed-goods list, and what a
   depositor can take away (846-style snapshot, CSV, EPCIS 2.0).

   November 2026 starts on a Sunday. Three house bills arrive in bond:
   general cargo on Sun 1 Nov (40 days), spirits on Mon 2 Nov (21 days),
   perishables on Tue 3 Nov (4 days). A fourth, perishable too, is released
   and leaves before its limit."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [kontor.custody.clocks :as clocks]
            [kontor.custody.export :as export]
            [kontor.custody.ledger :as ledger]
            [kontor.custody.ledger-test :as lt :refer [at]]
            [kontor.custody.ops :as ops])
  (:import [java.time LocalDate]))

(def bond ["DC" "BOND"])

(defn- book []
  (let [conn (lt/bootstrap)]
    (ops/define-bin! conn {:facility "DC" :seq-id "BOND" :zones #{:in-bond}})
    (d/transact conn [{:db/id "cm" :kontor.contact-mech/code "ACME-POSTAL"
                       :kontor.contact-mech/type :postal-address}
                      {:kontor.partner-contact-mech/partner [:kontor.partner/external-id "D-ACME"]
                       :kontor.partner-contact-mech/contact-mech "cm"}
                      {:kontor.postal-address/contact-mech "cm"
                       :kontor.postal-address/address1 "1 Harbour Rd"
                       :kontor.postal-address/city "Mississauga"
                       :kontor.postal-address/region "ON"
                       :kontor.postal-address/postal-code "L5T 0A1"}])
    (doseq [[hb class arrived] [["A" :general 1] ["S" :spirits 2] ["P" :perishable 3] ["R" :perishable 3]]]
      (ops/define-unit! conn {:id (str "CCN-" hb) :kind :ccn :depositor "D-ACME" :consignee "D-ACME"})
      (ops/define-unit! conn {:id (str "HB-" hb) :kind :house-bill :depositor "D-ACME" :parent (str "CCN-" hb)
                              :commodity-class class :description (str "cargo " hb)})
      (ops/arrive! conn {:units [(str "CCN-" hb)] :in-bond? true :time (at arrived 8)})
      (ops/receive! conn {:unit (str "HB-" hb) :to bond :good 10 :time (at arrived 10)}))
    (ops/release-evidence! conn {:units ["HB-R"] :ref "rns:9001" :time (at 4 9)})
    (ledger/record-event! conn (lt/move :departing (at 4 11) "HB-R" 10 bond (ledger/virtual :outside-out)))
    conn))

(deftest clocks-run-from-arrival-by-commodity-class
  (let [conn (book)
        cs (clocks/clocks (d/db conn) (at 5 12))]
    (is (= [["HB-P" 2 :due-soon (LocalDate/parse "2026-11-07") (LocalDate/parse "2026-11-09")]
            ["HB-S" 18 :ok (LocalDate/parse "2026-11-23") (LocalDate/parse "2026-11-24")]
            ["HB-A" 36 :ok (LocalDate/parse "2026-12-11") (LocalDate/parse "2026-12-14")]]
           (mapv (juxt :unit :days-left :status :expires-on :report-due) cs))
        "released goods have no clock; a Saturday expiry is reported on Monday")
    (is (= [:safe-keeping :forfeiture :safe-keeping] (mapv :after cs)))))

(deftest the-unclaimed-list-is-a-query
  (let [conn (book)
        db (d/db conn)]
    (is (= [] (clocks/unclaimed-list db (at 8 9))) "Sunday: nothing due yet")
    (testing "Monday 9 Nov: the perishables, with the D4-1-5 fields"
      (is (= [{:ccn "CCN-P" :unit "HB-P" :qty 10M :description "cargo P"
               :importer {:name "Acme Imports" :address "1 Harbour Rd, Mississauga, ON, L5T 0A1"}
               :arrived (at 3 8) :expires-on (LocalDate/parse "2026-11-07") :after :safe-keeping}]
             (clocks/unclaimed-list db (at 9 9)))))
    (testing "Tuesday 24 Nov: still the perishables, and now the spirits"
      (is (= ["HB-P" "HB-S"] (sort (map :unit (clocks/unclaimed-list db (at 24 9)))))))
    (testing "goods released and gone drop off"
      (ops/release-evidence! conn {:units ["HB-P"] :ref "rns:9002" :time (at 10 9)})
      (ledger/record-event! conn (lt/move :departing (at 10 11) "HB-P" 10 bond (ledger/virtual :outside-out)))
      (is (= ["HB-S"] (map :unit (clocks/unclaimed-list (d/db conn) (at 24 9))))))))

(deftest a-depositor-takes-its-history-away
  (let [conn (book)
        r (ops/receive! conn {:unit "HB-2" :to lt/a01 :good 5 :time (at 2 9)})
        ;; a wrong scan of Acme's, corrected
        wrong (ops/receive! conn {:unit "HB-1" :to lt/a01 :good 3 :time (at 2 10)})]
      (ops/declare-error! conn (:event-id wrong)
                          {:time (at 2 12)
                           :corrective [(ops/receive-event (d/db conn) {:unit "HB-1" :to lt/a01 :good 4
                                                                        :time (at 2 10)})]})
      (ops/transfer-ownership! conn {:unit "HB-1" :at lt/a01 :qty 1 :to-depositor "D-BETA"
                                     :reason :sold-in-store :time (at 3 9)})
      (let [db (d/db conn)]
        (testing "846: on-hand per unit and condition, only the depositor's"
          (let [snap (export/stock-snapshot db "D-BETA" (at 6 0))]
            (is (= [{:unit "HB-1" :item nil :lot nil :condition :good :on-hand 1M :allocated 0M}
                    {:unit "HB-2" :item nil :lot nil :condition :good :on-hand 5M :allocated 0M}]
                   (:items snap)))
            (is (= "unit,condition,on-hand\nHB-1,good,1\nHB-2,good,5\n"
                   (str/replace (export/csv [:unit :condition :on-hand] (:items snap)) "\r" "")))))

        (testing "EPCIS 2.0: Acme's events, the error declared, nothing of Beta's"
          (let [doc (export/epcis-document db "D-ACME" {:from (at 0 0) :to (at 30 0)})
                evs (get-in doc ["epcisBody" "eventList"])
                by-id #(some (fn [e] (when (= (str "urn:uuid:" %) (get e "eventID")) e)) evs)
                wrong-ev (by-id (:event-id wrong))]
            (is (= "2.0" (get doc "schemaVersion")))
            (is (= "ADD" (get wrong-ev "action")))
            (is (= {"declarationTime" "2026-11-02T12:00:00Z" "reason" "incorrect_data"}
                   (dissoc (get wrong-ev "errorDeclaration") "correctiveEventIDs")))
            (is (= 1 (count (get-in wrong-ev ["errorDeclaration" "correctiveEventIDs"]))))
            (is (not-any? #(= "urn:x-kontor:bizstep:error-declaration" (get % "bizStep")) evs))
            (is (nil? (by-id (:event-id r))) "Beta's receipt is not in Acme's export")
            (is (= ["arriving" "receiving"] (take 2 (map #(get % "bizStep") evs))))
            (is (= ["in-bond"] (get (first evs) "kontor:flagsSet")))
            (testing "the transfer shows Acme only as the giving owner"
              (let [t (first (filter #(= "urn:x-kontor:bizstep:transfer-ownership" (get % "bizStep")) evs))]
                (is (= [{"type" "owning_party" "source" "urn:x-kontor:party:D-ACME"}] (get t "sourceList")))
                (is (nil? (get t "destinationList")))))
            (is (string? (json/write-str doc)))
            (is (= (count evs) (count (get-in (json/read-str (export/epcis-json db "D-ACME"
                                                                               {:from (at 0 0) :to (at 30 0)}))
                                              ["epcisBody" "eventList"])))))))))
