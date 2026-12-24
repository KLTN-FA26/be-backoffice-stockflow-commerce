# ADR-0020: Print methods, and the print rules a design is checked against

Status: accepted (2026-12-14, owner decisions of 2026-12-13 and 2026-12-14); decision 9 replaced by ADR-0023 (2026-12-22:
a warehouse, not a producer, declares what it prints). Built on branch
`feat/design-print-methods`. Plan: rescope-handoff `plans/design-3d-print-2026-12-12/` (`KE-HOACH.md` §3, §4, §10, §11;
`THIET-KE-DU-LIEU.md`). Reverses the decision of 2026-12-02 that removed "maximum colours" and "colour system"
(`V20270206000100`) and the "print technique is later scope" line of kltn-docs 01 and 12. Builds on ADR-0010 (printing
is done by producers outside the system) and ADR-0007 (cross-schema foreign keys).

## Context

Until this change a customization template knew one print fact, `print_color` (`FULL_COLOR` or `BLACK_ONLY`). Nothing
said how a cup would be printed, how many colours that way allows, whether white is an ink, where a frame sits on a cup
of a given size, or what a producer must be able to do to take the job. The 3D designer let a customer draw anything,
and the Production Coordinator found out at review - or the producer found out after the order.

The business sells printed cups and bags, printed by outside producers by screen, dry offset, offset or flexo. What a
design may contain depends on the method, the kind of product and the layout (one side, two sides, all round), and
sometimes on one variant whose mould differs. The configuration changes while designs are waiting, and approved designs
must not change with it.

## Decisions

**1. Three tiers of rules, one place that merges them.** A print method (`product.print_methods`) carries its
specification: ink mode, colour limit, the white rules, tone mode, minimum line and text sizes, special inks, the
over-limit policy and the artwork form for a tapered cup. A matrix cell (`product.print_method_rules`, print product
type x layout) allows the method on a kind of product and carries the geometry: frame or seam, margins, bleed, and
optionally its own colour limit. A variant exception (`product.print_variant_rules`) switches a cell off or on for one
variant, or overrides a value. The print product type of a template is the variant's manual type when it has one,
else the ACTIVE type matching the model's shape and material. `PrintRuleResolver` is the only code that merges the
tiers; `product.effective_print_rule` repeats it in SQL for the database's own checks, and `PrintRuleSqlParityIntegrationTest`
pins the two together. A `BLACK_ONLY` template still allows one colour and no white whatever the method.

**2. Resolution is per template, not per variant.** A variant can have several customization templates and a draft
keeps the template it was drawn on, so options are read by `templateId` (`PrintMethods.optionsOf`). Exceptions stay
keyed by variant. The merged geometry must be the template's shape's (a frame for a cup on one or two sides, a seam all
round, neither for a bag), and a frame must fit the template's own printable band - at most its middle circumference on
one side, half of it on two, at most its height (`PrintCellValues.bandError`, problem `BAND`). An option that fails is
not offered and is reported in "look a variant up" (`/print-methods/effective`, `incomplete[]` with its `problem`).

**3. A fingerprint of the effective rule, not a rules version.** Editing one exception must not mark every waiting
design of the method stale, and a manual type assignment must not go unnoticed. Each `PrintOption` carries
`PrintRuleFingerprint` (a hash of its 23 rule values); a rendered artifact stores the fingerprint it was rendered under
(`design_artifact.print_rule_fingerprint`), and a file rendered under another fingerprint than the current rule's is
outdated, as a file rendered on another template version is. There is no `rules_version` column anywhere.

**4. Colours are counted over the whole design.** One set of plates or screens prints the whole cup, so the count is
the number of inks the whole layout needs, not per side. The inks are the layout document's `print.inks` list; the
server checks every element colour against it and analyses stored images itself (`DesignImageAnalysisService`,
`LayoutInks`) rather than trusting the browser's count: a colour measured in an image is counted whether the layout
lists it or not (2026-12-24; until then a differing reading was only a review flag). The approved snapshot freezes method, layout, the colour and
plate counts the coordinator confirmed, and the effective rule as JSON (`design_snapshot.print_rule`).

**5. Three levels of finding.** `LayoutPreflight` grades each finding `BLOCK`, `REVIEW` or `NOTE`. What the machine
counts for certain blocks submission and the customer can fix it (merge colours, reduce an image to N colours, switch
method, turn the underbase off); what it cannot count for certain goes through with a review flag
(`design_draft.review_flags`) the reviewer sees; notes travel in the dossier. A method whose `over_limit_policy` is
`REVIEW` turns colour and tone findings into review flags, and an approval over the limit then needs a reason
(`design_snapshot.over_limit_reason`). Geometry always blocks. This reverses decision B18 ("every finding blocks").

**6. A Sales pre-review step.** A submitted design waits for Sales first (`SALES_REVIEW`), then for the coordinator
(`PENDING_REVIEW`). Sales know the quantity and budget, which decide the method in practice; Sales forward or return,
they never edit. The step is recorded on the round's design rows and as decisions of its own; the coordinator's review
and permission are unchanged.

**7. Staff never change the method.** The print file and the spec sheet are exported by the customer's browser for the
method chosen, and the artwork form depends on the method; the server cannot redraw them. A reviewer who thinks another
method fits returns the design with a suggested method (`design_decision.suggested_print_method_code`), and the customer
accepts it in one click and exports again.

**8. Descriptive only in quotes.** Method, layout and confirmed colours appear beside the SKU on quote, order and
production-order lines and on the customer SKU list (`print` in each, from `SkuDesign.print` / `product :: spi
SnapshotPrints`). No price, fee or total reads them: quotes never price by colour (owner decision 2026-12-13). The
colour count tells the coordinator what to pass to Accounting, nothing more; the plate fee stays a typed figure.

**9. Producer capability per line.** A producer declares the methods it prints (`printMethodIds`); a production order
takes only the lines its producer can print (`LinePrintMethods`), and the rest is drawn up for another producer
(409 `PRODUCER_PRINT_METHOD_NOT_DECLARED` when nothing fits). A line with no method is not checked.

**10. Source files beside the rendered files.** A customer may attach vector originals (AI, PDF, EPS, SVG, CDR;
`design.design_source_file`), frozen into the snapshot and handed to the producer with the dossier. A file is
recognised by extension and first bytes and stored under the type of its format, never the browser's guess. An AI file
that is a PDF passes the same active-content check as a PDF; a ZIP-shaped CDR must hold CorelDRAW's drawing stream.

**11. No transition flag.** The system has demo data only (QD-1), so every rule above is on for every design: demo rows
were backfilled by a new demo migration, and there is no feature flag, dual rule or legacy-nullable column.

## Consequences

- The admin edits methods, the matrix, types and exceptions on one screen (`/admin/print-methods`), with the history
  of every change (`product.print_rule_changes`, one change set per save) and, before saving a method, a preview of
  what it would do (`POST /print-methods/{id}/impact`: templates and variants losing, changing or gaining an option, and
  the waiting designs it may make stale). Nothing is refused for usage; the counts inform.
- An approved design never changes with the configuration; a waiting one whose files no longer match the fingerprint
  cannot be approved and goes back to the customer to export again.
- The SQL function and the Java resolver must change together; the parity test fails when they drift. The band check
  is Java only - it depends on each model's measures, which the database does not compute.
- `product` asks `design` and `order` through `product :: spi` (`PrintMethodDesigns`, `PrintMethodProducers`,
  `SnapshotPrints`); until a module answers, its count is shown as unknown, never as 0.
- The coordinator gets a per-project summary of methods, colours, flags and files
  (`GET /design-projects/{id}/print-summary`) to brief Accounting and choose producers.

## Deferred

- **Removing `print_color`.** Pending the owner's decision on the "ink must be black" rule: until then `BLACK_ONLY`
  stays a template property and wins over the method (decision 1).
- **Minimum quantity and lead time per method and producer**, which belong with the pricing flow done later.
- **A plate ledger**: who keeps a set of plates or screens, since when, until when, and re-making them after expiry.
