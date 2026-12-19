# ADR-0022: A quote is drawn from a costed pricing request; the cost carries the freight

Status: accepted (2026-12-18, owner decisions of 2026-12-18). Built on branch `feat/quote-deal-costing`. Plan:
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
address, the batches and the cartons of each - and its parameters freeze (D1). The Production Coordinator locks the
route: the warehouse and a producer per line (D5); the system proposes nothing. The Accountant types one unit cost per
line, freight included, on that route: a request sheet has exactly one break, at 1 carton (D3). A revision replaces a
request (SUPERSEDED) and goes through routing and costing again; the costs of an earlier request with the same
fingerprint and route are reused while in force (D13).

**2. A quote is drawn from a COSTED request, and only sent while that request is QUOTED.** Drawing copies the request's
lines, batches and address, suggests a price from its sheet and moves the request to QUOTED; cancelling the quote unsent
gives the request back (COSTED). Sales change only the price of each line, the plate fees and a surcharge (6.2); a
newer revision is taken by rebasing the draft on it (D12), which is also how a merge ask absorbed into a quote, or
changes the customer asked, reach it. A supplement is drawn from a SUPPLEMENT request of the order it amends (D16).
Stated twice: `Quote.requireDeliveryPlan` / `QuoteService.requireRequestReady`, and `quote_send_ready()`.

**3. No freight on a quote.** The unit cost includes the carriage, so a standard quote drawn from a request has no
origin warehouse, no per-line shipping surcharge and no SHIPPING_FEE line (`tg_quote_no_freight`), and the quote's
shipping estimate and its permissions are gone. The order follows the request's route (L3).

**4. The SKU-level sheets of before are closed.** `V20270421002000` moves every SKU-level sheet still in force to
CLOSED; from then on a sheet in force names its request (`ck_sku_cost_sheet_in_force_of_request`, D4). The rows stay:
the bands on sent quotes point at them. Draft quotes with no request are cancelled, since they could never be sent.

## Consequences

- Orders and quotes born before the change (seeded history, fixtures) keep their freight lines and their SKU-level band
  snapshots; they confirm, ship and invoice as before. Only a new send needs a request.
- A quote line has one price, at its cartons, so a quote drawn now can no longer be below its MOQ, and the margin report
  shows one break per line for it. Historic multi-break quotes still read as they were sent.
- The copy of a parent SKU's sheet to its revision (`CostSheet.copiedFor`, T2) has no caller and could not produce a
  valid row any more; it waits for removal.
- A supplement that only removes order lines still needs a request line, since a request has at least one.
