(ns kontor.custody.schema
  "kontor-custody companion schema (ADR-173): the ledger of goods a
   warehouse HOLDS for others (bailment) — a 3PL, a customs sufferance or
   bonded warehouse, a container freight station.

   Custody is not ownership. Nothing here is ever valued and nothing here
   posts to the GL: the warehouse's books see only what it bills (revenue)
   and what it owes on a claim (liability). That is why this is a module of
   its own and not a flag on `kontor.inventory`, whose `receive!`/`issue!`
   write valuation layers and GL postings in the same transaction (ADR-059).

   Entities:
     :kontor.custody.unit      — the legal custody lot: a container, a cargo
                                 control number, a house bill, a warehouse
                                 receipt. Nests (container → CCN → house bill).
     :kontor.custody.hu        — a handling unit (pallet, carton, ULD);
                                 nests. SSCC or an internal LPN.
     :kontor.custody.item      — an optional, depositor-scoped SKU. Much
                                 freight has none: \"12 cartons, 340 kg\".
     :kontor.custody.position  — one stock identity: depositor × unit ×
                                 item × lot × HU × location × condition,
                                 keyed by a deterministic string.
     :kontor.custody.event     — an append-only, EPCIS-shaped fact: what
                                 happened (step), when (valid time), who,
                                 where, why, with which documents.
     :kontor.custody.line      — a signed quantity on a position. Every
                                 event's lines balance (ADR-173 §2).

   Locations are kontor.inventory's facility locations (bins), reused as
   they are. Virtual locations (outside, loss, found, in transit) are bins
   of a `:virtual` facility, so goods entering or leaving custody are a
   balanced move like any other.

   The only writer is `kontor.custody.ledger/record-event!`."
  (:require [datahike.api :as d]
            [kontor.inventory.schema :as inv-schema]))

(def ^:private unit-attrs
  [{:db/ident       :kontor.custody.unit/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "Stable external id, e.g. a CCN, house-bill or container number
                     prefixed by kind. Unique across the book."}
   {:db/ident       :kontor.custody.unit/kind
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "#{:container :ccn :house-bill :warehouse-receipt :order-receipt}."}
   {:db/ident       :kontor.custody.unit/parent
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The enclosing unit: a house bill's CCN, a CCN's container."}
   {:db/ident       :kontor.custody.unit/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The :kontor.partner who deposited the goods (the bailor)."}
   {:db/ident       :kontor.custody.unit/consignee
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.unit/refs
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/many
    :db/doc         "Document references as \"kind:value\" strings
                     (\"ccn:…\", \"hbl:…\", \"mbl:…\", \"container:…\", \"seal:…\")."}
   {:db/ident       :kontor.custody.unit/description
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.unit/declared-pieces
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one
    :db/doc         "What the intake documents say arrives. The tally is
                     checked against this; it is never the stock."}
   {:db/ident       :kontor.custody.unit/declared-weight-kg
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.unit/declared-volume-m3
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}])

(def ^:private hu-attrs
  [{:db/ident       :kontor.custody.hu/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "SSCC or internal license-plate number."}
   {:db/ident       :kontor.custody.hu/type
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "#{:pallet :carton :uld :container :tote}."}
   {:db/ident       :kontor.custody.hu/parent
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The enclosing handling unit (a carton on a pallet)."}])

(def ^:private item-attrs
  [{:db/ident       :kontor.custody.item/key
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "\"<depositor external-id>|<sku>\": SKUs are the depositor's own."}
   {:db/ident       :kontor.custody.item/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.item/sku
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.item/description
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.item/uom
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one}])

(def ^:private position-attrs
  [{:db/ident       :kontor.custody.position/key
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "Deterministic key over every dimension, with a sentinel
                     for absent ones (`kontor.custody.ledger/position-key`)."}
   {:db/ident       :kontor.custody.position/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.position/unit
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.position/item
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.position/lot
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.position/hu
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.position/location
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "A :kontor.facility-location."}
   {:db/ident       :kontor.custody.position/condition
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "#{:good :damaged :quarantine}. Damage is per piece, so it
                     is a stock dimension, not a status of the unit."}])

(def ^:private event-attrs
  [{:db/ident       :kontor.custody.event/id
    :db/valueType   :db.type/uuid
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "Minted by the device that saw it happen, so a retried scan
                     is the same event (ADR-173 §7)."}
   {:db/ident       :kontor.custody.event/step
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "Business step, CBV-style: :arriving :receiving :storing
                     :packing :picking :loading :departing :holding
                     :release-evidence :transfer-ownership :stock-taking :adjusting …"}
   {:db/ident       :kontor.custody.event/time
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc         "When it happened (valid time). When it was recorded is the
                     transaction's instant."}
   {:db/ident       :kontor.custody.event/actor-uid
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "Who recorded it: a :kontor.actor (ADR-150)."}
   {:db/ident       :kontor.custody.event/read-point
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc         "Where it was observed: dock door, device, bin."}
   {:db/ident       :kontor.custody.event/reason
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.event/refs
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/many
    :db/doc         "Business-transaction references, \"kind:value\"."}
   {:db/ident       :kontor.custody.event/evidence
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/many
    :db/doc         "References to photos and documents (blob ids, URLs)."}
   {:db/ident       :kontor.custody.event/units
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/doc         "The custody units this event's status changes apply to."}
   {:db/ident       :kontor.custody.event/flags-set
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/many}
   {:db/ident       :kontor.custody.event/flags-unset
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/many}
   {:db/ident       :kontor.custody.event/corrects
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "On an :error-declaration, the earlier event it declares in
                     error (its lines are reversed at that event's own time).
                     On any other event, the erroneous event it replaces."}
   {:db/ident       :kontor.custody.event/note
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.event/content-hash
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc         "SHA-256 of the canonical event: a replay with the same id
                     must carry the same content."}])

(def ^:private line-attrs
  [{:db/ident       :kontor.custody.line/event
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.line/position
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.line/qty
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one
    :db/doc         "Signed quantity in the position's unit of count."}
   {:db/ident       :kontor.custody.line/time
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc         "The event's valid time, copied onto the line so that a
                     position's history is one index walk."}])

(def ^:private order-attrs
  [{:db/ident       :kontor.custody.order/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "A release order (the X12 940 side): the depositor asks us to
                     let goods go to a named carrier."}
   {:db/ident       :kontor.custody.order/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.order/unit
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.order/item
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.order/qty
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.order/carrier
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc         "Who may collect. Fictitious pickups are about a quarter of
                     cargo-theft incidents, so departure must name this carrier."}

   {:db/ident       :kontor.custody.allocation/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity}
   {:db/ident       :kontor.custody.allocation/order
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.allocation/position
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.allocation/qty
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.allocation/closed-by
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The event that picked (or voided) it. Open allocations
                     reduce available-to-promise."}

   {:db/ident       :kontor.custody.event/order
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.event/carrier
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc         "The carrier that collected, as checked at the gate."}
   {:db/ident       :kontor.custody.event/closes
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/doc         "Allocations this event picks or voids."}])

(def ^:private zone-attrs
  [{:db/ident       :kontor.custody.zone/kinds
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/many
    :db/doc         "On a :kontor.facility-location: what the bin may hold —
                     #{:in-bond :exam :hold :hazmat :temperature}. A bin with no
                     zone kinds is domestic."}])

(def ^:private correction-attrs
  [{:db/ident       :kontor.custody.event/refers-to
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc         "A late fact about a closed period: the event is dated now
                     (closed periods take no new lines) and names the time it
                     is about."}
   {:db/ident       :kontor.custody.count/event
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The counting event this counted figure belongs to."}
   {:db/ident       :kontor.custody.count/position
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.count/expected
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one
    :db/doc         "The book's figure as of the count's time, read inside the
                     transaction that recorded the count."}
   {:db/ident       :kontor.custody.count/counted
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}

   {:db/ident       :kontor.custody.period/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "A billing period, e.g. \"2026-10\". Closed once invoiced:
                     no event or line may then be dated inside it (invariant 8)."}
   {:db/ident       :kontor.custody.period/start
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.period/end
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc         "Exclusive."}
   {:db/ident       :kontor.custody.period/closed-at
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}])

(def ^:private clock-attrs
  [{:db/ident       :kontor.custody.unit/commodity-class
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "Decides the storage-limit clock for goods under customs
                     control (kontor.custody.clocks/limits): :general,
                     :perishable, :nuclear, :restricted (firearms, weapons,
                     tobacco, vaping), :spirits. Absent = :general."}])

(def ^:private billing-attrs
  [;; capture rules: which step yields which billable measurement
   {:db/ident       :kontor.custody.rule/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity}
   {:db/ident       :kontor.custody.rule/step
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "The event step it applies to, or :storage-day for the daily
                     occupancy measurement."}
   {:db/ident       :kontor.custody.rule/basis
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "The charge basis, e.g. :handling/carton-in, :storage/carton-day."}
   {:db/ident       :kontor.custody.rule/measure
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one
    :db/doc         "How the quantity is measured (kontor.custody.capture/measures)."}
   {:db/ident       :kontor.custody.rule/facility
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/doc         "Facility code the rule is limited to (absent: every facility).
                     A customs shed bills carton-days, a DC pallet-days."}

   ;; activities: single-entry measurement rows
   {:db/ident       :kontor.custody.activity/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "depositor|basis|source|unit — deterministic, so capture and the
                     daily storage run are idempotent."}
   {:db/ident       :kontor.custody.activity/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.activity/unit
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.activity/basis
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.activity/qty
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.activity/day
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/doc         "When the billable thing happened (the event's valid time, or
                     the storage day's start). Decides the billing period."}
   {:db/ident       :kontor.custody.activity/event
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The custody event it was captured from, in the same transaction."}
   {:db/ident       :kontor.custody.activity/voided-by
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The error declaration that voided its event."}

   ;; waivers: explicitly unbilled, still accounted for
   {:db/ident       :kontor.custody.waiver/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity}
   {:db/ident       :kontor.custody.waiver/activity
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.waiver/event
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.waiver/reason
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.waiver/actor
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   ;; rate card, versioned by valid time
   {:db/ident       :kontor.custody.rate/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity}
   {:db/ident       :kontor.custody.rate/depositor
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "Absent: the house rate, used when the depositor has none."}
   {:db/ident       :kontor.custody.rate/basis
    :db/valueType   :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.rate/price
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.rate/valid-from
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.rate/free-days
    :db/valueType   :db.type/long
    :db/cardinality :db.cardinality/one
    :db/doc         "Storage only: days from the unit's arrival that are not charged."}

   ;; charges: activity × rate
   {:db/ident       :kontor.custody.charge/id
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity
    :db/doc         "The activity's id: one charge per activity."}
   {:db/ident       :kontor.custody.charge/activity
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.charge/rate
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.charge/price
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.charge/amount
    :db/valueType   :db.type/bigdec
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.charge/free?
    :db/valueType   :db.type/boolean
    :db/cardinality :db.cardinality/one}
   {:db/ident       :kontor.custody.charge/invoice-line
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/doc         "The kontor invoice line that bills it. Once set, the charge
                     is final: re-rating reports a delta, never an edit."}])

(def schema
  (vec (concat unit-attrs hu-attrs item-attrs position-attrs event-attrs line-attrs zone-attrs
               order-attrs correction-attrs clock-attrs billing-attrs)))

(defn install!
  "Install the custody schema (and kontor.inventory's, for facilities and
   bins). Idempotent."
  [conn]
  (inv-schema/install! conn)
  (d/transact conn schema))
