# ADR-0023: The warehouse prints; there is no producer

Status: accepted (2026-12-22, owner decisions of 2026-12-22). Design:
`docs/superpowers/specs/2026-12-22-warehouse-prints-and-handover-design.md`. Amends ADR-0010 (printing by producers
outside the system), ADR-0020 decision 9 (producer capability per line), ADR-0021 (who keeps a plate set) and ADR-0022
decision 5 (feasibility and costing facts by producer). Everything else in them stands.

## Context

Since the rescope a production order was sent to a **producer**: a record with its own address, contact, sending channel
and print methods, chosen by the Production Coordinator after the shipping warehouse. In the business the goods are
printed where they are stored. The coordinator therefore chose the same place twice, could choose two different ones, and
the system wrote messages to a partner that does not exist.

## Decisions

**1. The warehouse is the printer.** The coordinator chooses one warehouse for an order: it prints what the order lacks
and ships the whole order. Who prints a production order is its `receiving_warehouse_id`; there is no second choice and
no record of a workshop inside the warehouse. Stock still never moves between warehouses.

**2. A warehouse prints only what it declares** (`ordering.warehouse_print_profile`, `warehouse_print_method`, edited at
`/warehouse-print-profiles`). A warehouse that declared nothing prints nothing - the opposite of the producer's rule,
where declaring nothing meant every method. The minimum quantity and lead time per method stay figures to read; they
refuse nothing. A line whose design has no print method (approved before methods existed) is printed anywhere.

**3. The chosen warehouse must print every line of the order**, also a line covered by stock: a shortage found later is
printed there. An order mixing methods needs one warehouse doing them all; when none does, Sales split the pricing
request. Checked at three moments: at the feasibility confirmation (`PRICING_REQUEST_NO_WAREHOUSE`,
`tg_pricing_request_producible`), at the choice of the warehouse (`WAREHOUSE_CANNOT_PRINT`, in Java only: the
profile may change afterwards) and at sending (the same code, `tg_production_order_printable`, which also
wants the warehouse ACTIVE). `WarehousePrintCapability` is the one Java place that answers it.

**4. A plate set is kept by a warehouse** (`plate_set.holder_warehouse_id`).

**5. Nothing is sent out of the system.** The e-mail to the producer, its signed public file links and the assistant's
drafting of messages to it are removed. Sending a production order records it and draws its slip.

## Consequences

- `V20270422000400` lets every existing warehouse print every active method and every one a design was
  approved with, so no order under way is stopped; the
  coordinator then narrows it. A new warehouse prints nothing until its methods are declared.
- The producers' names, contacts and addresses are dropped with no archive (QD-1). Slips already drawn keep the name
  they were printed with. `PlateSetCause.REMAKE_PRODUCER` and the `plate_making` rows holding it stay as history.
- Two live plate sets of one SKU that came to stand in one warehouse were merged; the older is retired.
- The endpoints, fields and permission named after producers are gone, so the back office must be released together with
  this change.
- Recording the finished cartons and handing them over to the warehouse is the next step of the same design (§7).
