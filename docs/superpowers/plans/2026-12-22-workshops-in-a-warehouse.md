# Workshops in a warehouse — implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:executing-plans (native, one session). Steps use checkbox
> (`- [ ]`) syntax.

**Goal:** a warehouse has one or more workshops; each production order is printed by one of them, which keeps the plates.

**Architecture:** `ordering.workshop` + `workshop_print_method` replace `warehouse_print_profile` / `warehouse_print_method`
(rewritten inside `V20270422000400`, not on `develop` yet). A warehouse prints a method when one of its ACTIVE workshops does,
so every existing "can this warehouse print it" check keeps its shape. `production_order.workshop_id` is tied to the receiving
warehouse by a composite foreign key; the plate set's keeper becomes a workshop.

**Tech stack:** Java 21, Spring Boot 3.5 / Modulith 1.4, PostgreSQL 16, Flyway.

**Spec:** `docs/superpowers/specs/2026-12-22-workshops-in-a-warehouse-design.md` (approved 22/12). Section numbers below are its.

## Global constraints

- `V20270422000400` is edited in place; merged and demo migrations are never touched. No new migration for this work.
- Every invariant twice: aggregate or service, and the database. `role_permission` changes advance `app_role.version`.
- `procurement -> order`, never the reverse; `inventory` never depends on `order` (a port in `inventory :: spi`).
- Lock order: `customer_order -> production_order -> plates | warehouse-capacity -> SKU`. Workshops are read unlocked.
- Code and javadoc in English; Vietnamese only in docs, `_vi` bundles and seed data.
- One ACTIVE workshop: the coordinator does nothing more than today. Two or more: `workshopId` and `lines` are required.
- Error codes: `WORKSHOP_NOT_FOUND` 404; `WORKSHOP_CODE_TAKEN`, `WORKSHOP_NAME_TAKEN`, `WORKSHOP_INACTIVE`,
  `WORKSHOP_CANNOT_PRINT`, `WORKSHOP_CHOICE_REQUIRED` 409.

## Review focus

1. Two coordinators draw up the same lacking cartons for two workshops at once: together never more than lacking (task 3).
2. A warehouse whose last workshop was deactivated: every line is unprintable there, one with no method included; no NPE on the
   missing method (task 2).
3. A draft moved to another workshop: its plates are chosen again, and a stale plate action on it is not lost (task 3, 4).
4. A make-up production order closed short: only what it did not bring may be drawn up again (task 5).
5. A workshop renamed after sending: the production order, the slip and the lot trace keep the name sent (task 3, 6).

## Task 1 — schema, seed, QA SQL

**Files:** `V20270422000400__ordering_warehouse_prints.sql`; `tools/db/qa/*` that insert production orders, plate sets or
profiles (`99_warehouse_print_profile.sql` becomes `99_workshop.sql`); `tools/db/seed/gen_seed_test_data.py`; `support/WarehousePrints`,
`support/PlateSetRows`; `WarehousePrintsMigrationUpgradeTest`; `schema.dbml`.

**Produces:** `ordering.workshop`, `ordering.workshop_print_method`, `production_order.workshop_id` / `workshop_name`,
`plate_set.holder_workshop_id`, SQL functions `ordering.workshop_prints(workshop, method)` and
`ordering.warehouse_prints(warehouse, method)`; permissions `workshops:READ|CREATE|UPDATE`.

- [ ] Workshops: one per warehouse, code `XI-<prefix>`, name `Xưởng in <warehouse name>`, all methods in use (§8).
- [ ] `tg_workshop_kept`: warehouse and code never change, no delete.
- [ ] `check_production_order`: workshop fixed once sent, `workshop_name` written once with `sent_at`;
      `tg_production_order_printable` also requires the workshop ACTIVE and printing every line.
- [ ] Make-ups: drop `ux_production_order_make_up_live`; the carton trigger counts every production order of the card
      (open: ordered, closed: received, cancelled: 0) against the card's missing cartons.
- [ ] QA: every refusal of §8's list, plus two sets of a SKU at two workshops of one warehouse accepted.
- [ ] Run `mig.sh`, `qa.sh` on a scratch PostgreSQL.

## Task 2 — workshops and what a warehouse prints

**Files:** create `domain/Workshop`, `WorkshopStatus`, `WorkshopRepository`, `WorkshopPrintTerms`, `entity/WorkshopJpaEntity`,
`WorkshopPrintMethodJpaEmbeddable`, `repository/WorkshopJpaRepository`, `WorkshopRepositoryAdapter`, `service/WorkshopService`,
`controller/WorkshopController`; delete the `WarehousePrintProfile*` classes; modify `WarehousePrintCapability`, `PrintingWarehouses`,
`PrintMethodWarehousesAdapter`, `OrderResources`, `ErrorCode`, bundles. Tests: `WorkshopTest`, `WarehousePrintCapabilityTest`,
`WorkshopIntegrationTest` (from `WarehousePrintProfileIntegrationTest`).

**Produces:**
```java
Workshop.create(UUID warehouseId, String code, Details details, Instant at); void change(Details); void activate(); void deactivate();
record Workshop.Details(String name, String managerName, String managerPhone, Integer standardLeadDays, Map<UUID, WorkshopPrintTerms> printMethods)
WorkshopRepository: Optional<Workshop> find(UUID); Map<UUID, Workshop> findAll(Collection<UUID>);
                    Map<UUID, List<Workshop>> activeOf(Collection<UUID> warehouseIds); List<Workshop> search(UUID warehouseId, WorkshopStatus); Workshop save(Workshop)
WarehousePrintCapability: unprintable(warehouseIds, lines); requirePrints(warehouseId, lines);
                    Map<UUID, List<Unprintable>> unprintableBy(Collection<Workshop>, lines); requireWorkshopPrints(Workshop, lines)
```
- [ ] Two workshops, one method each, print a mixed order together; an inactive one does not count; no active workshop prints nothing.

## Task 3 — a production order names its workshop

**Files:** `ProductionOrder`, its entity, repository adapter, search; `ProductionOrderService`, `ShippingWarehouseService`,
`ProductionOrderController`, `ProductionOrderDispatch` / slip, `ProductionOrderLabels`, `DelayAlertService`.

**Produces:**
```java
ProductionOrderService.drawUp(UUID salesOrderId, int batchSeq, WorkshopChoice choice, UUID by)
record WorkshopChoice(UUID workshopId, Map<UUID, Integer> cartonsByLine)   // both nullable; WorkshopChoice.NONE
ProductionOrder.Draft gains workshopId (null: unchanged); ProductionOrder.moveTo(UUID warehouseId, UUID workshopId); send(String workshopName, UUID by, Instant at)
ShippingWarehouseService.Coverage gains List<CancelledDraft> cancelledDrafts
GET /api/v1/production-orders/workshop-options
```
- [ ] §5.2 choices, limits and refusals; §5.3 edit and send; §5.4 the draft follows or is cancelled; §5.8 lead time per batch.
- [ ] The batch's shortage leaves out make-up production orders: their goods are for the card, never for a later batch.

## Task 4 — the workshop keeps the plates

**Files:** `PlateSet`, `PlateSetService`, `PlateUsageQuery`, `PlateSetJpaEntity`, `PlateSetController`, `PricingCostService`,
`ProductionOrderController` (line warning).

- [ ] Every "kept at the warehouse" becomes "kept by the workshop"; transfer takes `workshopId`, the receiver ACTIVE.
- [ ] A line warns (`plateInUseElsewhere`) when another workshop has a production order in production with that set.

## Task 5 — make-ups and replacements

**Files:** `ProductionOrderService`, `ShortfallMakeUpProductionListener`, a `contracts` event with its notification, controller.

- [ ] One active workshop: drawn up by the system for the lines it prints; anything left, or several workshops: the coordinator is told.
- [ ] `POST /api/v1/production-orders/make-ups`; cartons = missing - held - what the card's other production orders bring.
- [ ] A replacement takes `workshopId`.

## Task 6 — read sides

**Files:** schedule, sample queue, goods receipt views, lot trace (`inventory :: spi LotPrinters`), warehouse options, assistant.

- [ ] `workshopId`, `workshopCode`, `workshopName` on each; list and schedule filter by `workshopId`; the sent name wins.

## Task 7 — documents and checks

- [ ] ADR-0023, `CLAUDE.md`, `README.md`, the earlier design's superseded parts, javadoc.
- [ ] `tools/verify.py`; the test groups of §9; a fresh reviewer on the branch diff; push `claude/great-dirac-cnf9wm`.
