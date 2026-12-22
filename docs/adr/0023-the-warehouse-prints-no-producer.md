# ADR-0023: The warehouse prints, in its own workshops; there is no producer

Status: accepted (2026-12-22, owner decisions of 2026-12-22). Designs:
`docs/superpowers/specs/2026-12-22-warehouse-prints-and-handover-design.md` (no producer, handover) and
`docs/superpowers/specs/2026-12-22-workshops-in-a-warehouse-design.md` (the workshops, decided later the same day; where
the two differ, this one holds). Amends ADR-0010 (printing by producers
outside the system), ADR-0020 decision 9 (producer capability per line), ADR-0021 (who keeps a plate set) and ADR-0022
decision 5 (feasibility and costing facts by producer). Everything else in them stands.

## Context

Since the rescope a production order was sent to a **producer**: a record with its own address, contact, sending channel
and print methods, chosen by the Production Coordinator after the shipping warehouse. In the business the goods are
printed where they are stored. The coordinator therefore chose the same place twice, could choose two different ones, and
the system wrote messages to a partner that does not exist.

## Decisions

**1. The warehouse is the printer.** The coordinator chooses one warehouse for an order: it prints what the order lacks
and ships the whole order. Stock still never moves between warehouses.

**2. A warehouse has one or more workshops** (`ordering.workshop`, `/workshops`), each with its code, name, person in
charge, standard lead time and the print methods it declares. A workshop belongs to one warehouse for good and is never
deleted, only taken out of use. A production order is for one workshop of its receiving warehouse
(`production_order.workshop_id`, a composite foreign key keeps the two together); its name is copied when it is sent.
The data starts with one workshop per warehouse, and while there is one nothing has to be chosen.

**3. With several workshops in use the coordinator chooses**, and the system suggests nothing: which workshop, which lines
and how many cartons (409 `WORKSHOP_CHOICE_REQUIRED` without them; `GET /production-orders/workshop-options` gives the
facts). A batch may be split over several production orders, one line even over two workshops: what one was given is not
lacking for the next, under the sales order's lock.

**4. A workshop prints only what it declares.** One that declared nothing prints nothing - the opposite of the producer's
rule, where declaring nothing meant every method. The minimum quantity and lead time per method are figures to read; they
refuse nothing. A line whose design has no print method (approved before methods existed) is printed by any workshop.

**5. The chosen warehouse must print every line of the order**, each at one of its workshops in use, also a line covered by
stock: a shortage found later is printed there. When no warehouse does, Sales split the pricing request. Checked at the
feasibility confirmation (`PRICING_REQUEST_NO_WAREHOUSE`, `tg_pricing_request_producible`), at the choice of the
warehouse (`WAREHOUSE_CANNOT_PRINT`, in Java only: the workshops may change afterwards), and at drawing up and sending
for the one workshop (`WORKSHOP_CANNOT_PRINT`, `WORKSHOP_INACTIVE`; sending again in `tg_production_order_printable`).
`WarehousePrintCapability` is the one Java place that answers it.

**6. A workshop keeps the plate sets** (`plate_set.holder_workshop_id`): at most one live set of a SKU at each. Printing at
another workshop, of the same warehouse or not, moves the set there when printing starts, or makes a new one the company
bears.

**7. Nothing is sent out of the system.** The e-mail to the producer, its signed public file links and the assistant's
drafting of messages to it are removed. Sending a production order records it and draws its slip.

## Consequences

- `V20270422000400` gives every existing warehouse one workshop printing every active method and every one a design was
  approved with, so no order under way is stopped; the coordinator then narrows it. A new warehouse prints nothing until
  it has a workshop.
- An order moved to another warehouse takes its drafts to the only workshop there; where there are several, or it does not
  print a draft whole, the draft is cancelled and named in the answer, and drawn up again.
- The production order of a make-up delivery is still drawn up by the system where the warehouse has one workshop; where
  it has several the coordinator is told and draws it up (`POST /production-orders/make-ups`). A shortfall card may have
  several production orders; the cartons, not the card, are what is made once. A make-up not handed
  over yet that loses a carton has it printed again, drawn up by the coordinator, as often as it takes: a damaged one
  once its write-off posts, a lost one - it may turn up - only with their note saying why it will not.
- Taking a workshop out of use is never refused: what was sent to it goes on, its drafts are not sent.
- The producers' names, contacts and addresses are dropped with no archive (QD-1). Slips already drawn keep the name
  they were printed with. `PlateSetCause.REMAKE_PRODUCER` and the `plate_making` rows holding it stay as history.
- Two live plate sets of one SKU that came to stand in one workshop were merged; the older is retired.
- The endpoints, fields and permission named after producers are gone, so the back office must be released together with
  this change.
- The finished cartons are handed over to the warehouse by the coordinator, each production order on its own
  (`V20270422000500`).
