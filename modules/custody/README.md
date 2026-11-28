# kontor-custody

The ledger of goods a warehouse **holds for others**: a third-party
logistics (3PL) warehouse, a customs sufferance or bonded warehouse, a
container freight station. (ADR-173)

Use `kontor.custody` for a depositor’s freight. Receiving it changes the
warehouse’s custody balances. Billing for handling and storage creates
warehouse revenue. For stock the warehouse owns, use
[`kontor.inventory`](../inventory/README.md), which connects physical
moves to valuation layers and GL postings.

## Package structure

The JVM namespaces ship in the `kontor` artifact. Application code usually
starts with `ops` for the warehouse floor and `billing` for the billing desk.

| Namespace under `kontor.custody` | Responsibility |
|---|---|
| `schema` | Install custody attributes and the inventory facility and bin schema. |
| `ops` | Define units, bins and orders. Receive, move, allocate, pick, ship and correct freight. Read the unit card. |
| `ledger` | Record balanced events or atomic batches and query stock by valid time and transaction time. |
| `status` | Resolve inherited flags and enforce release evidence, holds and bin segregation inside the writer. |
| `capture` | Measure event lines under the billing rules. The ledger calls it during the stock transaction. |
| `billing` | Configure rules and rates, measure storage, rate activity, check leakage, draft invoices and accrue revenue. |
| `clocks` | Calculate storage deadlines and assemble the unclaimed list. |
| `export` | Produce depositor-scoped snapshots, CSV and EPCIS JSON-LD. |

## Try a receipt and bill for it

Start a REPL from the repository root with `clojure -M`. This example
uses a fresh in-memory book. For a persistent book, use a Datahike
connection with the kernel schema installed via `kontor.core/install-schema!`.

```clojure
(require '[datahike.api :as d]
         '[kontor.core :as core]
         '[kontor.partner.schema :as partner]
         '[kontor.invoice.schema :as invoices]
         '[kontor.custody.schema :as custody]
         '[kontor.custody.ledger :as ledger]
         '[kontor.custody.ops :as ops]
         '[kontor.custody.billing :as billing])

(def conn (core/create-test-db))
(partner/install! conn)
(custody/install! conn)
(ledger/ensure-virtual-locations! conn)
(invoices/install! conn)

(d/transact conn [{:kontor.partner/external-id "D-ACME" :kontor.partner/name "Acme Imports"}
                  {:kontor.facility/code "DC" :kontor.facility/name "Distribution centre"
                   :kontor.facility/type :warehouse}])
(ops/define-bin! conn {:facility "DC" :seq-id "DOCK" :type :staging})
(ops/define-unit! conn {:id "HB-1" :kind :house-bill :depositor "D-ACME"
                        :declared-pieces 30})

(def november {:from #inst "2026-11-01" :to #inst "2026-12-01"})
(ops/define-period! conn {:id "2026-11" :start (:from november) :end (:to november)})
(billing/define-rule! conn {:step :receiving :basis :handling/carton-in
                            :measure :pieces-in :facility "DC"})
(billing/define-rate! conn {:basis :handling/carton-in :price 1.50M
                            :valid-from (:from november)})

;; Keep the scan UUID and timestamp with the device message for retries.
(def scan {:id (ledger/new-event-id) :time #inst "2026-11-02T09:00:00Z"
           :unit "HB-1" :to ["DC" "DOCK"] :good 28 :damaged 2 :actor "dock-1"})
(ops/receive! conn scan)
(ledger/on-hand (d/db conn) {:group-by [:unit :condition]})
;; => {{:unit "HB-1", :condition :good} 28M, {:unit "HB-1", :condition :damaged} 2M}

(billing/rate! conn november)
(billing/leakage (d/db conn) november) ; one charge waiting for an invoice
(def draft (billing/draft-invoice! conn {:depositor "D-ACME" :period "2026-11"
                                         :invoice-id "WH-ACME-NOV" :issue-date (:to november)}))
(:kontor.invoice/total-net (d/entity (d/db conn) (:invoice-eid draft)))
;; => 45.00M
```

The draft is ready for review. To post it, configure the book’s chart
and sales journal and call `kontor.document.invoice/send!` with the
country posting builder. The [billing test](test/kontor/custody/billing_test.clj)
shows the Canadian setup, a full month of storage, invoice posting and
accrual. The [warehouse scenario](test/kontor/custody/scenario_test.clj)
follows bonded freight through arrival, damage, putaway and partial release.

## Model

- **Custody unit**: the legal lot (container, cargo control number, house
  bill, warehouse receipt). Units nest.
- **Handling unit**: a pallet, carton or ULD (SSCC or internal LPN). Units nest.
- **Item**: optional, scoped to the depositor. Much freight has none.
- **Position**: one stock identity, i.e. depositor × unit × item × lot × handling unit ×
  location × condition, keyed by a deterministic string.
- **Event**: an append-only, EPCIS-shaped fact: step, valid time, actor,
  read point, reason, document refs, evidence, status flags.
- **Line**: a signed quantity on a position.

Locations are `kontor-inventory` bins. Goods entering or leaving custody
move to or from **virtual locations** (`outside-in`, `outside-out`, `loss`,
`found`, `in-transit`), so every event balances.

## Writing custom events

```clojure
;; Equivalent low-level receipt for an existing depositor, house bill and bin
(ledger/record-event! conn
  {:id (ledger/new-event-id) :step :receiving :time #inst "2026-11-02T09:00"
   :actor "dock-1" :refs ["hbl:HB-1"]
   :lines [{:position {:depositor "D-ACME" :unit "HB-1" :location (ledger/virtual :outside-in)} :qty -30}
           {:position {:depositor "D-ACME" :unit "HB-1" :location ["DC" "DOCK"]} :qty 30}]})
```

`record-event!` is the only writer. It refuses, with `:type` in `ex-data`:

| `:type` | when |
|---|---|
| `::ledger/unbalanced` | lines do not sum to zero per (depositor, unit, item, lot); only `:transfer-ownership` may cross depositors |
| `::ledger/negative-stock` | a physical position would go negative at the event's time **or any later time** |
| `::ledger/conflicting-replay` | the event id exists with different content (the same content is a no-op, `:status :duplicate`) |
| `::ledger/unknown-reference` | depositor, unit, item, handling unit, location, order or allocation does not exist |
| `::ledger/hu-split` | after the event, a handling unit would be in two places |
| `::status/segregation` | in-bond goods into a bin not zoned `:in-bond` or `:exam` |
| `::status/release-gate` | goods leaving custody (any line onto `outside-out`) while on hold, or in bond without release evidence |
| `::status/release-without-evidence` | `:released` set other than by a `:release-evidence` event citing a gateway message (`rns:…`, `release-notice:…`) |
| `::ledger/wrong-carrier` | goods leaving against an order with a carrier other than the order's |
| `::ledger/allocation-closed` | picking or voiding an allocation twice |
| `::ledger/period-closed` | the event, or one of its lines, is dated inside a closed billing period |
| `::ledger/already-corrected` | declaring an event in error a second time |
| `::ledger/not-correctable` | declaring an error declaration, or a pick that closed allocations, in error |
| `::ledger/not-declared` | a corrective event (`:corrects`) for an event that is not declared in error |
| `::ledger/invalid-event` | malformed: no UUID, lines sent for a step whose lines the writer derives, a negative count |

The checks run eagerly and again inside the transaction, which is the one
that counts when two scanners race. `record-events!` records several
events in one transaction, each checked against the book as the events
before it left it; non-negativity is checked on the end state.

## Corrections, counts, closed periods

Nothing is edited.

- **Error declaration** (EPCIS): `declare-error!` names a wrong event. The
  writer reverses its lines at the wrong event's own valid time, so stock
  reads as if it never happened at every valid time, while `:as-of-tx`
  still shows what the book believed. Corrective events (the right scan)
  travel in the same transaction and cite it. A status event declared in
  error stops counting too (a wrong in-bond flag no longer blocks).
- **Count**: `count!` counts a whole bin as of `:time` (the freeze is a
  valid-time convention, as in `kontor.inventory.count`). The writer reads
  the book as of that time inside the transaction, records expected vs
  counted per position, and books each variance to `:loss` or `:found`.
  An uncounted position counts as zero. `count-sheet` is the blind list.
- **Closed period**: `close-period!` makes a billing period final. A late
  fact is an `adjust!` dated now, with `:refers-to` the time it is about;
  the closed period's figures do not change.

## Reading

```clojure
(ledger/on-hand db {:group-by [:depositor :unit :location]
                    :as-of-valid #inst "2026-11-03"   ; what had happened by then
                    :as-of-tx    some-tx})            ; as the book knew it then
```

## Billing (`kontor.custody.billing`)

Event → billable activity → rate → charge → invoice a person sends.

- **Capture** happens in the event's own transaction. Rules are data in
  the book (`define-rule!`: step, basis, measure such as `:pieces-in` or
  `:hus-in`, optionally a `:facility`), so a billable step cannot be
  recorded without its billing trace. A rule scoped to a facility applies
  to the matching physical lines for each depositor and unit, including
  receipts split across facilities. Give separately priced services distinct
  bases. Record a boundary crossing separately from an internal move when
  their combined signed lines would leave its facility ambiguous. An error
  declaration voids the wrong event's activities. `record-storage!` writes
  one row per depositor × unit × basis × day, measured at day end;
  re-running a day after a late fact corrects it.
- **Rating** (`rate!`) prices activities against the rate card: house
  rates, depositor overrides, versioned by valid time, free days from
  the unit's arrival. A missing rate is reported, never billed as zero. A
  charge already on an invoice is never changed; a different result comes
  back as a delta for a credit or debit memo.
- **Invoice** (`draft-invoice!`) turns a depositor's unbilled charges for a
  period into a kontor draft invoice, one line per basis and price, with
  every charge linked to its line. When two callers select the same charges,
  the first draft commits and the stale transaction fails with
  `::billing/charges-changed`. Retry against the current book. An empty
  selection returns `nil`. A person sends it with the country's
  posting builder, e.g. `(kontor.l10n-ca.invoice/posting-builder
  {:ship-to-province :ON})` for HST.
- **Leakage** (`leakage`): activities with no charge, charges on no
  invoice, events missing an activity expected by the current rules and
  carrying no event waiver, stored days with no
  storage row, and voided activities that were already invoiced. `waive!`
  records an explicit decision not to bill.
- **Accrual** (`accrue-unbilled!`) books rated but unbilled revenue at the
  period's end (Dr unbilled receivables, Cr warehousing income per class),
  reversed on the next period's first day, through kontor.metering.

## Clocks (`kontor.custody.clocks`)

Goods in bond and not released have a storage-limit clock from arrival,
by commodity class (CBSA: 40 days general, 4 perishable, 14 nuclear, 14
restricted with forfeiture, 21 spirits). `clocks` lists them soonest
first; `unclaimed-list` is the list due on the first business day after
a limit expires, with importer, address, quantity, description, arrival
and CCN. Public holidays are not modelled yet.

## Exports (`kontor.custody.export`)

Each export takes a depositor and reads only that depositor's lines.

- `stock-snapshot`: an 846-style inventory advice (on hand and allocated
  per unit, item, lot and condition); `csv` for any rows.
- `epcis-document` / `epcis-json`: the depositor's events as EPCIS 2.0
  JSON-LD. Errors appear as `errorDeclaration` on the wrong event, with
  its corrective event ids. An ownership transfer shows each side only
  itself.

## Verbs (`kontor.custody.ops`)

Each builds one event and goes through `record-event!`, so every check
applies whichever surface calls it (screen, scanner, agent, API).

- Master data: `define-unit!`, `define-hu!`, `define-bin!` (with zones)
- Status: `arrive!` (optionally in bond), `release-evidence!`, `hold!`, `clear-hold!`
- Inbound: `receive!` (good/damaged per tally session), `receipt-status` (declared vs received, over/short)
- Moves: `move!`, `pack!`, `move-hu!` (the whole pallet, nested units included), `hu-contents`
- Outbound: `create-order!` (names the carrier), `allocate!` (oldest first, decided in the transactor), `available`, `pick!`, `depart!`, `depart-hus!` (whole pallets, the distribution centre's release)
- Corrections: `declare-error!` (with `:corrective` events built by `receive-event`, `move-event`), `adjust!` (to `:loss` / from `:found`, with a reason)
- Counts: `count-sheet`, `count!`, `count-figures`
- Ownership: `transfer-ownership!` (with a reason)
- Periods: `define-period!`, `close-period!`
- `unit-card`: every event on a custody unit in order, its flags and stock. The custody record an audit asks for, and the client's tracking view.

`scenario_test.clj` runs a consolidated container through a sufferance
warehouse: arrival in bond, a tally with damage, putaway, a partial
release that waits for the gateway message and goes only to the named
carrier, and an exam hold.

## Known limits

Billing supports flat rates and free days. Tiered rates and invoice
minimums remain open. A pick that closes allocations cannot yet be
declared in error. The clocks use weekdays only. The unclaimed list,
stock snapshot and EPCIS export still require an external integration
for filing, X12 encoding and GS1 identifiers respectively.
