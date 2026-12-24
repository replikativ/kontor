(ns kontor.document.invoice
  "Kernel-side **invoice-as-document** — lifecycle (create / send /
   mark-paid / cancel) + the per-doc status machine. The business
   workflow (GL posting, dispatch, recurring) lives in the companion
   `modules/invoice/` under the `kontor.invoice.*` prefix.

   The namespace split (doc/research/69 §6 #1) closed a prior collision:
     - this ns (kernel)    : the document + lifecycle
     - kontor.invoice.posting (companion): GL posting builder
     - kontor.invoice.bridge  (companion): external dispatch
     - kontor.invoice.schema  (companion): workflow-specific attrs

   Pre-2026-05 history: this was `kontor.invoice`; the rename frees the
   `kontor.invoice` prefix for the companion's workflow surface.

   Workflow:
     create!     — :draft state, no accounting impact
     send!       — :draft → :sent, creates the accounting transaction
                   via posting-builder (country-supplied; e.g.
                   l10n-de.invoice/posting-builder for SKR04)
     mark-paid!  — :sent → :paid (reconciliation calls this when a
                   bank-line settles the invoice's transaction)
     cancel!     — :sent → :cancelled, creates a reversal transaction
                   pointing at the original via :kontor.transaction/reverses

   Totals: caller may supply :kontor.invoice/total-net etc. directly, OR
   leave them blank and call `materialize-totals` to derive from
   line items. We don't auto-derive on create — letting the caller
   bring numbers from elsewhere (beleg's existing invoice schema,
   external billing system) avoids round-trip rounding mismatches."
  (:require [datahike.api :as d]
            [kontor.bitemporal :as kbt]
            [kontor.banking.payment-application :as papp]
            [kontor.banking.payment-term :as pt]
            [kontor.posting :as posting]
            [kontor.workflow.status-machine :as sm]
            [kontor.validation :as validation])
  (:import [java.util Date]))

;; ============================================================================
;; Total-line computation (from line items)
;; ============================================================================

(defn- line-net
  ^java.math.BigDecimal [{:kontor.invoice-line/keys [quantity unit-price]}]
  (.setScale (.multiply (bigdec quantity) (bigdec unit-price))
             2 java.math.RoundingMode/HALF_EVEN))

(defn- line-vat
  ^java.math.BigDecimal [{:kontor.invoice-line/keys [vat-rate] :as line}]
  (.setScale (.multiply (line-net line)
                        (.divide (bigdec vat-rate)
                                 (bigdec 100)
                                 6 java.math.RoundingMode/HALF_EVEN))
             2 java.math.RoundingMode/HALF_EVEN))

(defn materialize-totals
  "Compute :kontor.invoice/total-net + :total-vat + :total-gross from the
   invoice's line items, and return a map ready to merge onto the
   invoice. Pass to d/transact alongside the original create."
  [lines]
  (let [net (reduce #(.add ^java.math.BigDecimal %1 (line-net %2)) 0M lines)
        vat (reduce #(.add ^java.math.BigDecimal %1 (line-vat %2)) 0M lines)]
    {:kontor.invoice/total-net   net
     :kontor.invoice/total-vat   vat
     :kontor.invoice/total-gross (.add net vat)}))

;; ============================================================================
;; create!
;; ============================================================================

(declare create-tx-data send-tx-data mark-paid-tx-data cancel-tx-data
         flip-paid-on-settlement-tx-data)

(defn create-tx-data
  "Pure tx-data builder for `create!` (ADR-068). Returns the vector
   of [invoice-row line-row …] ready to transact."
  [db invoice-map]
  (when-not (:kontor.invoice/external-id invoice-map)
    (throw (ex-info ":kontor.invoice/external-id is required" {:invoice invoice-map})))
  (when-not (:kontor.invoice/issue-date invoice-map)
    (throw (ex-info ":kontor.invoice/issue-date is required" {:invoice invoice-map})))
  (when-not (seq (:kontor.invoice/lines invoice-map))
    (throw (ex-info ":kontor.invoice/lines must be non-empty" {:invoice invoice-map})))
  (let [lines (:kontor.invoice/lines invoice-map)
        tempid (str "invoice-" (:kontor.invoice/external-id invoice-map))
        ;; Materialize totals from lines unless caller supplied them.
        totals (cond-> {}
                 (not (:kontor.invoice/total-net   invoice-map)) (merge (materialize-totals lines)))
        ;; Apply payment-term if supplied; produces due-date +
        ;; optionally discount-deadline.
        term-frag (when-let [term-eid (:kontor.invoice/payment-term invoice-map)]
                    (let [term (d/pull db [:db/id :kontor.payment-term/net-days
                                           :kontor.payment-term/discount-pct
                                           :kontor.payment-term/discount-days]
                                       term-eid)
                          frag (pt/apply-term (:kontor.invoice/issue-date invoice-map) term)
                          ;; pt/apply-term returns :kontor.transaction/* keys; rename to :kontor.invoice/*
                          rename {:kontor.transaction/payment-term :kontor.invoice/payment-term
                                  :kontor.transaction/due-date     :kontor.invoice/due-date
                                  :kontor.transaction/discount-deadline :kontor.invoice/discount-deadline}]
                      (into {} (map (fn [[k v]] [(rename k k) v])) frag)))
        ;; Build line-item entity maps with sequential tempids and a
        ;; :kontor.invoice-line/invoice backref to the parent.
        line-tx (mapv (fn [i line]
                        (-> line
                            (dissoc :kontor.invoice/lines)
                            (assoc :db/id (str "line-" (:kontor.invoice/external-id invoice-map) "-" i)
                                   :kontor.invoice-line/invoice tempid
                                   :kontor.invoice-line/sequence (or (:kontor.invoice-line/sequence line) (inc i)))))
                      (range)
                      lines)
        ;; The invoice entity itself: original map + totals + term + lines refs.
        invoice-tx (-> invoice-map
                       (dissoc :kontor.invoice/lines)
                       (assoc :db/id tempid
                              :kontor.invoice/status :draft
                              :kontor.invoice/currency (or (:kontor.invoice/currency invoice-map) "EUR"))
                       (merge totals)
                       (merge term-frag)
                       (assoc :kontor.invoice/lines (mapv :db/id line-tx)))]
    (into [invoice-tx] line-tx)))

(defn create!
  "Create a draft invoice + its line items. `invoice-map` shape:

     {:kontor.invoice/external-id   String  ; required
      :kontor.invoice/issue-date    Date    ; required
      :kontor.invoice/seller        eid     ; partner ref
      :kontor.invoice/buyer         eid     ; partner ref
      :kontor.invoice/payment-term  eid     ; payment-term ref (optional)
      :kontor.invoice/currency      String  ; default \"EUR\"
      :kontor.invoice/lines         [<line-map> …]  ; required, ≥1
      :kontor.invoice/notes         [String]
      :kontor.invoice/buyer-reference String}

   Line maps:
     {:kontor.invoice-line/sequence  long
      :kontor.invoice-line/name      String
      :kontor.invoice-line/description String
      :kontor.invoice-line/quantity  bigdec
      :kontor.invoice-line/unit-code String
      :kontor.invoice-line/unit-price bigdec
      :kontor.invoice-line/vat-rate  bigdec
      :kontor.invoice-line/vat-category String
      :kontor.invoice-line/account   eid (optional override)}

   Auto-applies payment-term to compute :due-date + :discount-deadline
   when :payment-term is set.

   Auto-materializes :total-net / :total-vat / :total-gross from
   line items when not supplied.

   Returns the resulting tx-report; the new invoice's eid is in
   `(:tempids report)` keyed by the issued tempid.

   The pure tx-data builder is `create-tx-data` (ADR-068)."
  [conn invoice-map]
  (validation/transact-with-validation
   conn (create-tx-data (d/db conn) invoice-map)))

;; ============================================================================
;; send!
;; ============================================================================

(defn payment-terms
  "What an invoice (pulled map) agreed about when it is paid, as the
   attributes of the entry that posts it. Aging, collections and FIFO
   allocation read the due date from the entry; without it an invoice counts
   as due the day it is issued."
  [invoice]
  (let [{:kontor.invoice/keys [due-date discount-deadline payment-term]} invoice
        term (if (map? payment-term) (:db/id payment-term) payment-term)]
    (cond-> {}
      due-date          (assoc :kontor.transaction/due-date due-date)
      discount-deadline (assoc :kontor.transaction/discount-deadline discount-deadline)
      term              (assoc :kontor.transaction/payment-term term))))

(defn send-tx-data
  "Pure tx-data builder for `send!` (ADR-068). Composes the posting
   tx-data + the invoice update + the status-history row into ONE
   atomic vector. The transaction tempid is `-1` (build-transaction
   convention); callers extract the resulting eid from
   `(:tempids report)` under that key.

   Required keys in opts:
     :invoice-eid     — entity-id of the :draft invoice
     :posting-builder — fn (db invoice-pulled) → posting-input map

   Optional: :changed-by-uid, :reason, :reason-note, :supporting-doc,
             :changed-at (default now)."
  [db {:keys [invoice-eid posting-builder changed-by-uid reason reason-note
              supporting-doc changed-at]}]
  (let [inv (d/pull db
                    [:db/id :kontor.invoice/external-id :kontor.invoice/status
                     :kontor.invoice/issue-date :kontor.invoice/currency
                     :kontor.invoice/total-net :kontor.invoice/total-vat :kontor.invoice/total-gross
                     :kontor.invoice/buyer-reference
                     :kontor.invoice/due-date :kontor.invoice/discount-deadline
                     :kontor.invoice/payment-term
                     {:kontor.invoice/seller [:db/id :kontor.partner/external-id :kontor.partner/name
                                              :kontor.partner/tax-id]}
                     {:kontor.invoice/buyer  [:db/id :kontor.partner/external-id :kontor.partner/name
                                              :kontor.partner/tax-id]}
                     {:kontor.invoice/lines [:kontor.invoice-line/sequence
                                             :kontor.invoice-line/name
                                             :kontor.invoice-line/description
                                             :kontor.invoice-line/quantity
                                             :kontor.invoice-line/unit-code
                                             :kontor.invoice-line/unit-price
                                             :kontor.invoice-line/vat-rate
                                             :kontor.invoice-line/vat-category
                                             {:kontor.invoice-line/account [:db/id :kontor.account/code]}]}]
                    invoice-eid)]
    (when-not (= :draft (:kontor.invoice/status inv))
      (throw (ex-info "Only :draft invoices can be sent"
                      {:invoice-eid invoice-eid
                       :status (:kontor.invoice/status inv)})))
    (let [now (or changed-at (Date.))
          ;; Country module supplies the posting tx-data.
          tx-input (update (posting-builder db inv) :transaction
                           #(merge (payment-terms inv) %))
          tx (posting/build-transaction tx-input)
          ;; `build-transaction` uses -1 for the transaction tempid.
          tx-tempid -1
          status-tx (sm/record-status-change-tx-data
                     db
                     (cond-> {:entity invoice-eid
                              :entity-type :invoice
                              :facet :kontor.invoice/status
                              :from :draft
                              :to :sent
                              :changed-at now
                              :origin-transaction tx-tempid}
                       changed-by-uid (assoc :changed-by-uid changed-by-uid)
                       reason         (assoc :reason reason)
                       reason-note    (assoc :reason-note reason-note)
                       supporting-doc (assoc :supporting-doc supporting-doc)))]
      (-> (vec tx)
          (conj {:db/id invoice-eid :kontor.invoice/transaction tx-tempid})
          (into status-tx)))))

(defn send!
  "Transition a :draft invoice to :sent. Calls `(posting-builder db
   invoice-pulled)` to produce the accounting tx-data (country
   module's job — knows the chart conventions). Transacts the
   resulting transaction + sets :kontor.invoice/transaction backref +
   moves status :draft → :sent via the status machine (ADR-034 +
   ADR-038), all in ONE atomic tx through the gate (ADR-068).

   `posting-builder` returns a map with :transaction + :postings,
   the same shape posting/build-transaction accepts.

   `opts`:
     :vt-from / :vt-to  — valid-time bounds; default :vt-from is the
                          posting's `:kontor.transaction/effective-date`
                          (matching build-transaction's convention),
                          fallback to `now`.
     :changed-by-uid    — actor recorded on the :status-history row
     :reason            — codified reason (ADR-038)
     :reason-note       — free-text
     :supporting-doc    — ref to :audit-doc

   Returns `{:transaction-eid <eid>}`. The pure tx-data builder is
   `send-tx-data` (ADR-068)."
  ([conn invoice-eid posting-builder]
   (send! conn invoice-eid posting-builder nil))
  ([conn invoice-eid posting-builder {:keys [vt-from vt-to changed-by-uid
                                             reason reason-note supporting-doc]}]
   (let [now (Date.)
         db (d/db conn)
         tx-data (send-tx-data db
                               {:invoice-eid invoice-eid
                                :posting-builder posting-builder
                                :changed-by-uid changed-by-uid
                                :reason reason
                                :reason-note reason-note
                                :supporting-doc supporting-doc
                                :changed-at now})
         ;; Preserve build-transaction's vt-from convention: default
         ;; to the posting's :kontor.transaction/effective-date. Find it by
         ;; scanning the composed tx-data for the transaction row
         ;; (the only entity carrying :kontor.transaction/effective-date).
         eff-date (some :kontor.transaction/effective-date tx-data)
         report (validation/transact-with-validation
                 conn (kbt/with-vt tx-data
                        (or vt-from eff-date now)
                        (or vt-to kbt/forever)))]
     {:transaction-eid (get-in report [:tempids -1])})))

;; ============================================================================
;; mark-paid! / cancel!
;; ============================================================================

(defn mark-paid-tx-data
  "Pure tx-data builder for `mark-paid!` (ADR-068)."
  [db {:keys [invoice-eid changed-by-uid reason reason-note supporting-doc
              changed-at]}]
  (sm/record-status-change-tx-data
   db
   (cond-> {:entity invoice-eid
            :entity-type :invoice
            :facet :kontor.invoice/status
            :to :paid
            :changed-at (or changed-at (Date.))}
     changed-by-uid (assoc :changed-by-uid changed-by-uid)
     reason         (assoc :reason reason)
     reason-note    (assoc :reason-note reason-note)
     supporting-doc (assoc :supporting-doc supporting-doc))))

(defn mark-paid!
  "Flip a :sent (or :partially-paid) invoice to :paid via the status
   machine (ADR-034 + ADR-038). Called by the reconciliation hook
   when a bank-line settles the invoice's transaction; can also be
   invoked directly when payment is recorded out-of-band. Routes
   through the gate (ADR-068).

   `opts`:
     :vt-from / :vt-to  — valid-time bounds (default :vt-from = now)
     :changed-by-uid    — actor recorded on :status-history
     :reason / :reason-note / :supporting-doc — ADR-038

   The pure tx-data builder is `mark-paid-tx-data`."
  ([conn invoice-eid]
   (mark-paid! conn invoice-eid nil))
  ([conn invoice-eid {:keys [vt-from vt-to changed-by-uid
                             reason reason-note supporting-doc]}]
   (let [now (Date.)]
     (validation/transact-with-validation
      conn (kbt/with-vt (mark-paid-tx-data
                         (d/db conn)
                         {:invoice-eid invoice-eid
                          :changed-by-uid changed-by-uid
                          :reason reason
                          :reason-note reason-note
                          :supporting-doc supporting-doc
                          :changed-at now})
             (or vt-from now)
             (or vt-to kbt/forever))))))

(defn cancel-tx-data
  "Pure tx-data builder for `cancel!` (ADR-068). For :draft, returns
   just the status-history rows. For :sent, returns the reversal
   transaction + the status-history rows, all composed atomically."
  [db {:keys [invoice-eid changed-by-uid reason reason-note supporting-doc
              changed-at]}]
  (let [inv (d/pull db [:kontor.invoice/status :kontor.invoice/external-id
                        {:kontor.invoice/transaction
                         [:db/id :kontor.transaction/external-id
                          {:kontor.transaction/journal [:db/id]}]}]
                    invoice-eid)
        now (or changed-at (Date.))
        status-change-opts (cond-> {:entity invoice-eid
                                    :entity-type :invoice
                                    :facet :kontor.invoice/status
                                    :to :cancelled
                                    :changed-at now}
                             changed-by-uid (assoc :changed-by-uid changed-by-uid)
                             reason         (assoc :reason reason)
                             reason-note    (assoc :reason-note reason-note)
                             supporting-doc (assoc :supporting-doc supporting-doc))]
    (case (:kontor.invoice/status inv)
      :draft
      (vec (sm/record-status-change-tx-data db status-change-opts))
      :sent
      (let [original-tx (:kontor.invoice/transaction inv)
            original-tx-eid (:db/id original-tx)
            ;; Pull all postings of the original tx and negate.
            postings (->> (d/q '[:find ?p ?acct ?amt ?cur
                                 :in $ ?tx
                                 :where
                                 [?p :kontor.posting/transaction ?tx]
                                 [?p :kontor.posting/account ?acct]
                                 [?p :kontor.posting/amount ?amt]
                                 [?p :kontor.posting/commodity ?cur]]
                               db original-tx-eid)
                          (mapv (fn [[_p acct amt cur]]
                                  {:kontor.posting/account acct
                                   :kontor.posting/amount (.negate ^java.math.BigDecimal amt)
                                   :kontor.posting/commodity cur
                                   :kontor.posting/posted-at now})))
            reversal-ext (str (:kontor.invoice/external-id inv) "-REV")
            reversal-tx (posting/build-transaction
                         {:transaction
                          {:kontor.transaction/external-id reversal-ext
                           :kontor.transaction/journal (:db/id (:kontor.transaction/journal original-tx))
                           :kontor.transaction/effective-date now
                           :kontor.transaction/narration (str "Reversal of " (:kontor.invoice/external-id inv))
                           :kontor.transaction/state :posted
                           :kontor.transaction/posted-at now
                           :kontor.transaction/reverses original-tx-eid}
                          :postings postings})]
        (vec (concat reversal-tx
                     (sm/record-status-change-tx-data db status-change-opts))))
      (throw (ex-info "Cannot cancel invoice in current status"
                      {:invoice-eid invoice-eid
                       :status (:kontor.invoice/status inv)})))))

(defn cancel!
  "Cancel a :sent or :draft invoice via the status machine.
   For :draft, just flips status :draft → :cancelled.
   For :sent, also creates a reversal transaction that negates each
   posting and points at the original via :kontor.transaction/reverses
   (kernel ADR-007: never edit posted entries; reverse + re-post).
   Routes through the gate (ADR-068).

   `opts`:
     :vt-from / :vt-to  — valid-time bounds (default :vt-from = now)
     :changed-by-uid    — actor recorded on :status-history
     :reason / :reason-note / :supporting-doc — ADR-038

   The pure tx-data builder is `cancel-tx-data`."
  ([conn invoice-eid]
   (cancel! conn invoice-eid nil))
  ([conn invoice-eid {:keys [vt-from vt-to changed-by-uid
                             reason reason-note supporting-doc]}]
   (let [now (Date.)]
     (validation/transact-with-validation
      conn (kbt/with-vt (cancel-tx-data
                         (d/db conn)
                         {:invoice-eid invoice-eid
                          :changed-by-uid changed-by-uid
                          :reason reason
                          :reason-note reason-note
                          :supporting-doc supporting-doc
                          :changed-at now})
             (or vt-from now)
             (or vt-to kbt/forever))))))

;; ============================================================================
;; Reconciliation hook
;; ============================================================================

(defn- status-from-residual
  "The invoice status implied by the subledger residual (ADR-161).

   This is Odoo's shape — `payment_state` is COMPUTED from
   `amount_residual` (`account_move.py:_compute_payment_state`: residual
   zero → paid, residual non-zero with reconciliation rows → partial,
   otherwise not_paid) and is never set independently. Returns nil for
   \"no status change\", which is the honest answer when nothing has been
   applied: a `:settles` link with no cash behind it must not close an
   invoice."
  [applied open]
  (cond
    (not (pos? (.signum ^java.math.BigDecimal applied))) nil
    (<= (.signum ^java.math.BigDecimal open) 0) :paid
    :else :partially-paid))

(defn flip-paid-on-settlement-tx-data
  "Pure tx-data builder for `flip-paid-on-settlement` (ADR-068).
   Returns the status-change tx-data vector (empty when no invoice needs
   to move).

   AMOUNT-AWARE (ADR-161). This used to flip every referenced invoice
   straight to `:paid` with no comparison against gross, so a 10% deposit
   matched through reconciliation closed the invoice and the remaining
   90% stopped being collected. The status is now DERIVED from the
   `:payment-application` residual: `≤ 0 → :paid`, `> 0 with something
   applied → :partially-paid`, nothing applied → no-op."
  [db {:keys [settled-tx-eids changed-by-uid reason reason-note supporting-doc
              changed-at as-of-valid]}]
  (let [invoice-eids (d/q '[:find [?inv ...]
                            :in $ [?tx ...]
                            :where [?inv :kontor.invoice/transaction ?tx]]
                          db (vec settled-tx-eids))
        now (or changed-at (Date.))
        opts {:as-of-valid (or as-of-valid now)}
        moves (keep (fn [eid]
                      (let [current (:kontor.invoice/status
                                     (d/pull db [:kontor.invoice/status] eid))
                            applied (papp/applied-amount-of-invoice db eid opts)
                            open    (papp/open-amount-of-invoice db eid opts)
                            target  (status-from-residual applied open)]
                        (when (and target
                                   (not= target current)
                                   (sm/legal-transition? db :invoice
                                                         :kontor.invoice/status
                                                         current target))
                          [eid current target])))
                    invoice-eids)]
    (vec (mapcat
          (fn [[eid current target]]
            (sm/record-status-change-tx-data
             db
             (cond-> {:entity eid
                      :entity-type :invoice
                      :facet :kontor.invoice/status
                      :from current
                      :to target
                      :changed-at now
                      :reason (or reason :reconciled)}
               changed-by-uid (assoc :changed-by-uid changed-by-uid)
               reason-note    (assoc :reason-note reason-note)
               supporting-doc (assoc :supporting-doc supporting-doc))))
          moves))))

(defn flip-paid-on-settlement
  "The GL-only settlement bridge: given transactions that were settled
   OUTSIDE the reconciliation path (a hand-posted cash receipt, an
   import), walk each one's `:kontor.invoice/_transaction` backref and
   move the referenced invoice to the status its subledger residual
   implies. Routes through the gate (ADR-068).

   `commit-match!` no longer needs this — it writes the
   `:payment-application` row itself and `apply-payment-tx-data` derives
   the status in the same commit (ADR-161). This is for the settlements
   that path does not cover.

   Amount-aware: `≤ 0 residual → :paid`, `> 0 with something applied →
   :partially-paid`, nothing applied → no-op. An invoice already at the
   implied status is skipped, so the call is idempotent.

   Each invoice's :from is auto-detected (:sent or :partially-paid).

   `opts`:
     :vt-from / :vt-to  — valid-time bounds (default :vt-from = now;
                          e.g. bank-line's value-date)
     :changed-by-uid    — actor recorded on :status-history
     :reason            — codified reason (default :reconciled)
     :reason-note / :supporting-doc — ADR-038

   The pure tx-data builder is `flip-paid-on-settlement-tx-data`."
  ([conn settled-tx-eids]
   (flip-paid-on-settlement conn settled-tx-eids nil))
  ([conn settled-tx-eids {:keys [vt-from vt-to changed-by-uid
                                 reason reason-note supporting-doc]}]
   (let [now (Date.)
         tx-data (flip-paid-on-settlement-tx-data
                  (d/db conn)
                  {:settled-tx-eids settled-tx-eids
                   :changed-by-uid changed-by-uid
                   :reason reason
                   :reason-note reason-note
                   :supporting-doc supporting-doc
                   :changed-at now})]
     (when (seq tx-data)
       (validation/transact-with-validation
        conn (kbt/with-vt tx-data
               (or vt-from now)
               (or vt-to kbt/forever)))))))
