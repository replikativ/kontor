# kontor-custody

The ledger of goods a warehouse **holds for others**: a third-party
logistics (3PL) warehouse, a customs sufferance or bonded warehouse, a
container freight station. (ADR-173)

Custody is not ownership. Nothing here is valued and nothing here posts to
the GL. The warehouse's books see only what it bills and what it owes on a
claim. That is why this is a module of its own and not a flag on
`kontor-inventory`, whose `receive!`/`issue!` write valuation layers and GL
postings.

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

## Writing

```clojure
(require '[kontor.custody.schema :as custody] '[kontor.custody.ledger :as ledger])

(custody/install! conn)
(ledger/ensure-virtual-locations! conn)

;; 30 cartons of house bill HB-1 received at the dock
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
| `::ledger/unknown-reference` | depositor, unit, item, handling unit or location does not exist |

The checks run eagerly and again inside the transaction, which is the one
that counts when two scanners race.

## Reading

```clojure
(ledger/on-hand db {:group-by [:depositor :unit :location]
                    :as-of-valid #inst "2026-11-03"   ; what had happened by then
                    :as-of-tx    some-tx})            ; as the book knew it then
```

## Status

First slice: schema, single writer, on-hand. Next: handling-unit nesting,
zone segregation, status flags and the release gate, allocations,
corrections and closed billing periods, billing capture, clocks and exports.
