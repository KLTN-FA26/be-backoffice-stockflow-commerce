# ADR-0022: A quote is drawn from a costed pricing request; the cost carries the freight

Status: accepted (2026-12-18, owner decisions of 2026-12-18); amended 2026-12-20 (decision 5: no route)
and by ADR-0023 (2026-12-22: feasibility and costing facts by warehouse, no producer). Built on branch `feat/quote-deal-costing`. Plan:
rescope-handoff `plans/bao-gia-2026-12-18/` (`QUYET-DINH.md`, `THIET-KE-BE.md` D1-D17, `HOP-DONG-API.md`). Amends
ADR-0021: its margin policy, price zones, four-eyes price review and plate sets stand; its per-SKU cost sheet with carton
breaks, the copy of a parent's sheet to a revision (T2) and drafting a quote before any cost exist no more.

## Context

Under ADR-0021 a cost sheet belonged to a customer SKU, by carton break, and a quote could be drafted from any SKU of
the customer and priced against whatever sheet was in force. Trying the flow on the screens showed three faults. The
cost of a cup depends on who prints it and which warehouse it ships from, and nobody had chosen either when the
Accountant typed the cost. The freight was a second figure Sales worked out on the quote (a vehicle budget, then a fee by
distance), from an origin warehouse Sales were asked to pick although they do not run the warehouses. And a quote could
be drawn up, even sent, before anyone had costed it.

## Decisions

**1. A pricing request is the unit of costing.** Sales confirm a request - the customer's SKUs, cartons, the delivery
address, the batches and the cartons of each - and its parameters freeze (D1). The Production Coordinator confirms the
delivery schedule can be met, or returns it to Sales (decision 5). The Accountant types one base unit cost per line,
freight included: a request sheet has exactly one break, at 1 carton (D3). A revision replaces a request (SUPERSEDED)
and goes through confirmation and costing again; the costs of an earlier request of the customer with the same
fingerprint (SKUs, cartons, batches, address) are reused while in force (D13).

**2. A quote is drawn from a COSTED request, and only sent while that request is QUOTED.** Drawing copies the request's
lines, batches and address, suggests a price from its sheet and moves the request to QUOTED; cancelling the quote unsent
gives the request back (COSTED). Sales change only the price of each line, the plate fees and a surcharge (6.2); a
newer revision is taken by rebasing the draft on it (D12), which is also how a merge ask absorbed into a quote, or
changes the customer asked, reach it. A supplement is drawn from a SUPPLEMENT request of the order it amends (D16).
Stated twice: `Quote.requireDeliveryPlan` / `QuoteService.requireRequestReady`, and `quote_send_ready()`.

**3. No freight on a quote.** The unit cost includes the carriage, so a standard quote drawn from a request has no
origin warehouse, no per-line shipping surcharge and no SHIPPING_FEE line (`tg_quote_no_freight`), and the quote's
shipping estimate and its permissions are gone.

**4. The SKU-level sheets of before are closed.** `V20270421002000` moves every SKU-level sheet still in force to
CLOSED; from then on a sheet in force names its request (`ck_sku_cost_sheet_in_force_of_request`, D4). The rows stay:
the bands on sent quotes point at them. Draft quotes with no request are cancelled, since they could never be sent.

**5. No route (owner, 2026-12-20).** Locking a warehouse and a producer per line before costing, changing that route
(re-costing, the Sales Manager's approval) and an order following it are gone, with their tables, endpoints,
permissions and triggers. Before costing the coordinator only confirms feasibility (`feasibility_confirmed_*`, an
optional note, written once); this is refused while a line's print method is printed by no ACTIVE producer
(`PricingRequest.confirmFeasibility`, `tg_pricing_request_producible`, `PRICING_REQUEST_NO_PRODUCER`). The costing facts
show, as fixed facts and choosing none, every ACTIVE producer able to print each line and every ACTIVE warehouse, with
their addresses; Sales never see them. The cost depends on no producer or warehouse, so the fingerprint names neither
(`PricingFingerprint` v2). After the order is CONFIRMED the coordinator chooses its shipping warehouse and each
production order's producer freely among those able to print, as before this ADR. A request's cost is never typed again:
it is only extended. Status `AWAITING_ROUTE`, step `ROUTING`, `route_due_at` and the permission code
`production-pricing-routes` keep their names.

## Consequences

- Orders and quotes born before the change (seeded history, fixtures) keep their freight lines and their SKU-level band
  snapshots; they confirm, ship and invoice as before. Only a new send needs a request.
- A quote line has one price, at its cartons, so a quote drawn now can no longer be below its MOQ, and the margin report
  shows one break per line for it. Historic multi-break quotes still read as they were sent.
- The copy of a parent SKU's sheet to its revision (`CostSheet.copiedFor`, T2) has no caller and could not produce a
  valid row any more; it waits for removal.
- A supplement that only removes order lines still needs a request line, since a request has at least one.
