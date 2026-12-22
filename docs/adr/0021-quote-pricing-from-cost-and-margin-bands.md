# ADR-0021: Quote prices measured against the cost, a three-layer margin policy, and plate sets

Status: accepted (2026-12-15, owner decisions of 2026-12-15); a plate set is kept by a warehouse since ADR-0023
(2026-12-22). Built on branch `feat/quote-cost-margin`. Plan:
rescope-handoff `plans/bao-gia-2026-12-15/` (`KE-HOACH.md` §0, §3, §5; `THIET-KE-DU-LIEU.md`; `SOAT-THIET-KE.md`).
Replaces the reference-price check of kltn-docs 14 BR-10 as changed on 2026-11-26 (`QuotePriceCheck`: a line against
the customer's own price, else the SKU's standard price, held for the Sales Manager when more than 10 % below) and the
customer price list. Builds on ADR-0007 (cross-schema foreign keys), ADR-0010 (printing is done by producers outside
the system) and ADR-0020 (print methods; its "plate ledger" deferral is decided here).

## Context

A quote line was measured against a reference price - the customer's own, or the standard one of the SKU - and held
for the Sales Manager when it fell more than a threshold below it. Nothing in the system knew what a cup cost. A
reference price set months ago, or no reference at all, was the only guard, and the customer price list was a second
catalogue to keep in step with the first.

The business prints to the customer's design, through outside producers. Every customer SKU is its own product with its
own cost by quantity, and that cost moves with paper, ink and the producer's price: it is known for a while, not for
ever. The plates (or screens) a SKU is printed from are made once and reused, are kept by the producer, wear out and
expire - and the customer pays for them once per making. Sales must quote fast, must not learn the cost, and must not be
able to sell below it alone.

## Decisions

**1. The Accountant enters the cost; the system never works it out.** A cost sheet (`ordering.sku_cost_sheet`) is the
unit cost of one customer SKU by carton break (`sku_cost_break`, 1-10 breaks), valid from a day to a day (default 30
days, `pricing_policy.cost_validity_days`). One sheet in force per SKU (`uk_sku_cost_sheet_active`); a new one
supersedes it, nothing is edited, and the history is append-only (`sku_cost_sheet_change`). The cost of a price tier of
N cartons is the largest break at or below N; below the lowest break, after the sheet's last day or with no sheet there
is no cost (`BELOW_LOWEST_BREAK`, `COST_EXPIRED`, `NO_COST`). No price depends on print method or colour count (ADR-0020
facts stay descriptive).

**2. Margins are a markup on the cost, in three layers, the more specific winning.** The floor is cost x (1 + minimum
%), the suggested price cost x (1 + target %). The pair comes from the SKU's own band (`sku_margin_override`, optionally
per break, with a required reason), else the print product type's pair (`margin_policy_product_type`), else the company
default (`pricing_policy`). The Sales Manager sets them; every change is logged (`margin_policy_change`) and can be
previewed for its impact on waiting drafts first. There is **no ceiling price**, and **no price by customer or customer
group**: the customer price list, its screen and `catalog-customer-prices:*` go (B2.x).

**3. The band is worked out when read and frozen when sent.** Nothing stores a floor. A draft reads the cost in force
and the policy in force each time; sending, or asking for approval, writes onto each price tier the sheet, cost, pair,
floor, suggested price, the layer that gave the pair and the zone. A policy change moves every unsent draft at once and
never a sent quote.

**4. Four zones, two of them the Sales Manager's.** At or above the suggested price, and between floor and suggested
(recorded), the quote is sent. Below the floor, and below the cost, the existing price review (`quote_price_review`,
four eyes) holds it for the Sales Manager; below the cost needs a reason and is flagged "sold below cost". Sales see one
answer, "below floor", for both lower zones, and no figure, percent or message that names the cost.

**5. A quote cannot be sent without a cost in force for every tier.** It can be drafted; sending answers
`QUOTE_PRICING_NOT_READY` naming the lines. A missing cost opens a pricing request (`cost_request`): one open per SKU,
its sources (the customer's quote request, a design approved later, Sales asking, a quote drawn up again) merged into it,
due in working hours (`BusinessHours`), reminded, fulfilled by the sheet that covers it.

**6. Plates are a lifecycle the Production Coordinator keeps, not a line on the cost sheet.** A plate set (B2.0) is born
with the SKU when its design is approved, through `design :: spi PlateSets` implemented by `order`, in the same
transaction: make new, reuse the plates of the SKU the design revises, or make part of them; a method that makes its
plates every run costs them every time (`plate_reuse` REUSABLE / PER_RUN). States: NOT_MADE, then IN_USE, then RETIRED
(worn, damaged or lost by the workshop, replaced, SKU retired, other); EXPIRED is worked out when read from the method's
`plate_idle_months` and `plate_life_units`. At most one set not retired per SKU and keeper, at most one NOT_MADE; a set
may be shared by SKUs. The keeper is the producer of the first production order using the set, never typed. The plate
fee is charged **once per making** - required on the order that makes the plates, refused while a usable set exists -
and the set records the order that carried it (`fee_order_id`). Remaking after normal wear or after expiry is the
customer's (the Sales Manager approves a waiver); a workshop's damage or a change of producer is the company's. The
floor of a plate fee is its cost, with no markup.

**7. Five utilities keep the Accountant's work short.** (T1) a reminder before a cost expires and "extend the cost" in
one click (`origin = EXTENDED`, same breaks); (T2) a revision that reuses the plates copies the parent SKU's cost in force
(`COPIED_FROM_PARENT`); (T3) "copy from another SKU" and the costs of several SKUs of one quote request on one screen;
(T4) new cost sheets reach the Sales Manager as one daily digest (`cost_digest_time`); (T5) the cost of remaking plates is
prefilled with the last making's.

**8. Where it lives.** Cost sheets, margin policy, pricing requests and plate sets are `order`'s (schema `ordering`),
referencing `product.customer_skus` and `product.print_product_types` by foreign key. The margin report is `reporting`'s,
read through `order :: api`. Permissions: `sales-cost-sheets`, `sales-margin-policies`, `sales-cost-requests`,
`production-plate-sets`, `reporting-margins` (V20270420000400); Sales Staff hold only the pricing requests.

## Consequences

- The database states the rules a second time: one sheet in force, breaks born with their sheet and never edited, an
  extension or a copy with the same breaks, a band changed only while its sheet is in force, a band from a review only
  when the review approved it with the same reason, one open request per SKU (`tools/db/qa/99_sku_cost_sheet.sql`,
  `99_margin_policy.sql`, `99_cost_request.sql`).
- Knowing a floor and its percent gives the cost away (cost = floor / (1 + %)), so no DTO Sales read carries a cost, a
  percent or a margin; the margin policy needs a permission Sales Staff do not hold. When every SKU uses the default,
  one known (cost, floor) pair still reveals the rest - the product type and SKU layers make guessing harder, not
  impossible.
- `price_approval_setting`, `plate_fee_default`, the customer prices and `sales-pricing-settings` stay until the tasks
  that replace their readers (B2.3, B2.5) drop them.
- Quotes sent before the change keep their old reference snapshot; they are never re-measured.

## Deferred

- Quote and order progress tracking (part 2 of the plan).
- A dedicated "choose where to produce" feature: out of scope (owner, 2026-12-15); producer choice on the production
  order and the shipping warehouse carried from the quote are unchanged.
