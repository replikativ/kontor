(ns kontor.payroll-ca.pd7a
  "PD7A remittance helper. NOT an emitter — kontor does NOT file a
   PD7A because PD7A is CRA-to-employer correspondence. What kontor
   DOES do is total the three statutory CRA payable buckets (Income
   Tax / CPP / EI) for a remittance period so the consumer can remit
   via My Payment / online banking / paper voucher and record the
   matching cash payment.

   ## Remitter type → schedule

   | Type            | AMWA (avg monthly withholding)    | Remit by |
   |-----------------|-----------------------------------|----------|
   | :quarterly      | < $3,000 (new SMB)                | 15th after calendar quarter |
   | :regular        | ≤ $25,000                         | 15th of month following pay |
   | :accel-t1       | $25k–$99,999                      | 25th (paydays 1–15) / 10th of next month (paydays 16–end) |
   | :accel-t2       | ≥ $100,000                        | 3 working days after each weekly bucket |

   AMWA is computed from the second-prior calendar year. Consumer
   carries the type as configuration (`:remitter-type`).

   ## What kontor does and does NOT do

   - DOES compute totals per period + per RP.
   - DOES return an `:audit-doc` tx-data shape per ADR-068 for the
     remittance summary (consumer transacts it).
   - DOES NOT emit a PD7A form (there is no employer-filed PD7A form).
   - DOES NOT auto-remit (consumer holds CRA payment-channel creds).
   - DOES NOT assign the remitter type (consumer-configured)."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [kontor.money :as money]
            [kontor.reporting.report :as report])
  (:import [java.math BigDecimal]
           [java.time LocalDate]))

;; ============================================================================
;; Schedule helpers
;; ============================================================================

(def ^:private remitter-schedules
  "Per-remitter-type schedule metadata. See.2."
  {:quarterly {:label "Quarterly"
               :description "Remit by the 15th of the month after each calendar quarter"
               :cadence :calendar-quarter
               :due-day 15
               :due-offset-months 1}
   :regular   {:label "Regular"
               :description "Remit by the 15th of the month following pay"
               :cadence :calendar-month
               :due-day 15
               :due-offset-months 1}
   :accel-t1  {:label "Accelerated — Threshold 1"
               :description "Paydays 1–15 by 25th same month; 16–end by 10th of next month"
               :cadence :semi-monthly
               :due-day-15 25
               :due-day-end 10
               :due-offset-months-end 1}
   :accel-t2  {:label "Accelerated — Threshold 2"
               :description "Within 3 working days after each weekly bucket"
               :cadence :weekly
               :due-business-days-after 3}})

(defn remitter-types []
  (set (keys remitter-schedules)))

(defn describe-remitter-type [k]
  (get remitter-schedules k))

(defn- inst-of
  ^java.util.Date [^LocalDate ld]
  (java.util.Date/from
   (.toInstant (.atStartOfDay ld java.time.ZoneOffset/UTC))))

(defn- ld-of
  ^LocalDate [^java.util.Date d]
  (-> d .toInstant (.atZone java.time.ZoneOffset/UTC) .toLocalDate))

(defn last-day
  "The last day of a half-open period, from its EXCLUSIVE end: 1 June → 31
   May. A due date counts from it; counted from the exclusive end it lands
   one period late."
  ^java.util.Date [^java.util.Date exclusive-end]
  (inst-of (ld-of (java.util.Date. (dec (.getTime exclusive-end))))))

(defn- next-business-day-offset
  "Naive business-day offset — skips Sat/Sun, ignores statutory
   holidays. Per.4 #11 the proper holiday-aware version
   is a follow-up; this is enough for the helper to surface a date."
  [^LocalDate from days]
  (loop [d from remaining days]
    (cond
      (zero? remaining) d
      :else (let [d' (.plusDays d 1)
                  dow (.getValue (.getDayOfWeek d'))]
              (recur d' (if (or (= 6 dow) (= 7 dow))
                          remaining
                          (dec remaining)))))))

(defn next-due-date
  "Compute the next remittance due date given a remitter type + period
   end date. Returns a java.util.Date.

   `period-end` is the inclusive last day of the payroll period that
   triggered the remittance.

   Limitations: this is a calendar-day computation; statutory-holiday
   shifts are a follow-up. For :accel-t1 we
   return the larger of the two due dates if the period straddles
   the mid-month split."
  [remitter-type ^java.util.Date period-end]
  (let [schedule (get remitter-schedules remitter-type)
        _ (when-not schedule
            (throw (ex-info "Unknown remitter type"
                            {:remitter-type remitter-type
                             :known (remitter-types)})))
        ld (ld-of period-end)]
    (case remitter-type
      :quarterly
      (let [month (.getMonthValue ld)
            quarter (cond (<= month 3) 1 (<= month 6) 2 (<= month 9) 3 :else 4)
            ;; the month after the quarter; Q4's is January of the next year
            due (-> (LocalDate/of (.getYear ld) (int (* quarter 3)) 1)
                    (.plusMonths 1)
                    (.withDayOfMonth (:due-day schedule)))]
        (inst-of due))
      :regular
      (let [next-month (.plusMonths ld 1)
            due (LocalDate/of (.getYear next-month) (.getMonthValue next-month)
                              (:due-day schedule))]
        (inst-of due))
      :accel-t1
      (let [day-of-month (.getDayOfMonth ld)]
        (if (<= day-of-month 15)
          (inst-of (LocalDate/of (.getYear ld) (.getMonthValue ld) 25))
          (let [next-month (.plusMonths ld 1)]
            (inst-of (LocalDate/of (.getYear next-month) (.getMonthValue next-month) 10)))))
      :accel-t2
      (inst-of (next-business-day-offset ld 3)))))

;; ============================================================================
;; Liability totals
;; ============================================================================

(defn- bd-add
  ^BigDecimal [^BigDecimal a ^BigDecimal b]
  (.add a b))

(defn- postings-by-tag
  "`[posting amount]` of the entries [[sum-postings-by-tag]] counts."
  [db {:keys [tag rp-account-tag period-start period-end]}]
  (let [q '[:find ?p ?amount
            :in $ ?tag ?start ?end
            :where
            [?acct :kontor.account/tags ?at]
            [?at :kontor.account-tag/name ?tag]
            [?p :kontor.posting/account ?acct]
            [?p :kontor.posting/amount ?amount]
            [?p :kontor.posting/transaction ?tx]
            [?tx :kontor.transaction/effective-date ?ed]
            [(.before ^java.util.Date ?ed ?end)]
            (not [(.before ^java.util.Date ?ed ?start)])
            (not [?tx :kontor.transaction/settles-tax _])]
        q-with-rp '[:find ?p ?amount
                    :in $ ?tag ?rp ?start ?end
                    :where
                    [?acct :kontor.account/tags ?at]
                    [?at :kontor.account-tag/name ?tag]
                    [?p :kontor.posting/account ?acct]
                    [?p :kontor.posting/amount ?amount]
                    [?p :kontor.posting/account-tags ?rt]
                    [?rt :kontor.account-tag/name ?rp]
                    [?p :kontor.posting/transaction ?tx]
                    [?tx :kontor.transaction/effective-date ?ed]
                    [(.before ^java.util.Date ?ed ?end)]
                    (not [(.before ^java.util.Date ?ed ?start)])
                    (not [?tx :kontor.transaction/settles-tax _])]]
    (if (and rp-account-tag (not (str/blank? rp-account-tag)))
      (d/q q-with-rp db (name tag) rp-account-tag period-start period-end)
      (d/q q db (name tag) period-start period-end))))

(defn sum-postings-by-tag
  "What was withheld or accrued on accounts carrying the named tag in the
   half-open period [`period-start`, `period-end`), optionally filtered by
   an RP routing tag. Returns BigDecimal: positive = owed, negative = a
   credit (reversed payroll exceeding what the period accrued).

   Convention: liability accounts have credit balance → negative
   posting amounts, negated here (the employer's view of 'what we owe').

   An entry marked `:kontor.transaction/settles-tax` pays the liability and
   accrues none, so it does not count: remitting May's withholdings in June
   leaves June's own unchanged.

   Implementation note (kontor.posting + datalog set-semantics):
   `:find (sum ?amount)` over a single var collapses duplicate values
   in the relation. We fetch `[?p ?amount]` tuples (distinct by entity
   id), then sum in Clojure — guaranteed correct even when two
   independent postings happen to carry the same numeric amount
   (employee CPP + employer-side CPP-payable mirror, etc.)."
  [db opts]
  (.negate ^BigDecimal
           (reduce (fn [^BigDecimal a [_ ^BigDecimal v]] (.add a v))
                   0M (postings-by-tag db opts))))

(defn unmarked-remittances
  "Entries lowering what `tags` accrued in the period that look like payments
   to the authority: mark them `:settles-tax` and they stop counting. See
   `kontor.reporting.report/unmarked-tax-payments`."
  [db tags opts]
  (report/unmarked-tax-payments
   db (mapcat #(map first (postings-by-tag db (assoc opts :tag %))) tags)))

(defn pd7a-period-due
  "Compute the three statutory CRA payables owed for a remittance
   period. Returns a map suitable for both a remittance voucher and an
   `:audit-doc` of what was computed.

   Required opts:
     :period-start  inclusive (java.util.Date)
     :period-end    exclusive (java.util.Date)

   Optional:
     :rp-account-tag string — when supplied, filters postings to those
                              tagged with the RP routing tag.
     :remitter-type  one of :quarterly :regular :accel-t1 :accel-t2 —
                              used to compute the suggested due date.
     :as-of-tx :as-of-valid    bitemporal toggles forwarded to the
                              query (defaults to now/now).

   Returns:
     {:itx Money :cpp Money :ei Money :total Money
      :period-start :period-end
      :remitter-type :due-date (Date or nil)
      :to-review [tx …]   see [[unmarked-remittances]]
      :rp-account-tag}"
  [conn {:keys [period-start period-end rp-account-tag
                remitter-type as-of-tx as-of-valid]}]
  (when-not period-start (throw (ex-info ":period-start required" {})))
  (when-not period-end   (throw (ex-info ":period-end required" {})))
  (let [db (cond-> (d/db conn)
             as-of-tx     (d/as-of as-of-tx)
             as-of-valid  (d/valid-at as-of-valid))
        itx (sum-postings-by-tag db {:tag :ca-payroll-itx
                                     :rp-account-tag rp-account-tag
                                     :period-start period-start
                                     :period-end period-end})
        cpp (sum-postings-by-tag db {:tag :ca-payroll-cpp
                                     :rp-account-tag rp-account-tag
                                     :period-start period-start
                                     :period-end period-end})
        ei  (sum-postings-by-tag db {:tag :ca-payroll-ei
                                     :rp-account-tag rp-account-tag
                                     :period-start period-start
                                     :period-end period-end})
        total (bd-add (bd-add itx cpp) ei)]
    {:itx (money/money itx :CAD)
     :cpp (money/money cpp :CAD)
     :ei  (money/money ei  :CAD)
     :total (money/money total :CAD)
     :period-start period-start
     :period-end period-end
     :remitter-type remitter-type
     :due-date (when remitter-type (next-due-date remitter-type (last-day period-end)))
     :to-review (unmarked-remittances db [:ca-payroll-itx :ca-payroll-cpp :ca-payroll-ei]
                                      {:rp-account-tag rp-account-tag
                                       :period-start period-start :period-end period-end})
     :rp-account-tag rp-account-tag}))

;; ============================================================================
;; pd7a-period-due-tx-data (ADR-068 builder) — :audit-doc for the helper
;; ============================================================================

(defn pd7a-audit-doc-tx-data
  "Build an `:audit-doc` tx-data fragment recording the PD7A period
   summary. Consumer transacts via `transact-with-validation`.

   Each :audit-doc carries:
     :kontor.audit-doc/code     deterministic from RP + period
     :kontor.audit-doc/category :payroll-filing
     :kontor.audit-doc/title    'CRA remittance for RP — period'
     :kontor.audit-doc/description a human-readable summary
     :kontor.audit-doc/language consumer-supplied :en | :fr (default :en)"
  [{:keys [pd7a-summary language]
    :or {language :en}}]
  (let [{:keys [itx cpp ei total period-start period-end
                rp-account-tag due-date]} pd7a-summary
        rp (or rp-account-tag "ALL-RPS")
        title (format "CRA remittance for %s — period %s..%s"
                      rp (str period-start) (str period-end))
        desc (format "ITX: %s | CPP: %s | EI: %s | Total: %s%s"
                     (:amount itx)
                     (:amount cpp)
                     (:amount ei)
                     (:amount total)
                     (if due-date (str " | Due: " due-date) ""))]
    [{:kontor.audit-doc/code (str "PD7A-" rp "-" (.getTime ^java.util.Date period-end))
      :kontor.audit-doc/type :regulator-clearance
      :kontor.audit-doc/title title
      :kontor.audit-doc/description desc
      :kontor.audit-doc/uploaded-at (java.util.Date.)
      :kontor.audit-doc/category :payroll-filing
      :kontor.audit-doc/language language}]))
