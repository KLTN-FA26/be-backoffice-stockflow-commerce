# StockFlowCommerce — working notes for Claude Code

FPT University capstone **FA26SE029**, group **GFA26SE03**, 5 members, supervisor Nguyễn Minh Sang.
A finished-goods warehouse and B2B sales platform for a Vietnamese business whose cups and packaging
are printed to its wholesale customers' designs (decided 2026-10-06: B2B only). Since 2026-12-22
the warehouse prints (ADR-0023, `V20270422000400`): the Production Coordinator chooses one warehouse for an order, it
prints what the order lacks and ships it; there is no producer. A warehouse prints in its own workshops
(`ordering.workshop`, one or more; the coordinator chooses which one makes what). The printed cartons are received
into that warehouse and picked from stock like any other; the in-house production module of before is gone
(`V20261108000100`). Stock never changes
warehouse: transfer orders between warehouses are gone too (`V20261108000300`). Every order ships as a full
truckload through a load plan and nothing is collected on delivery: parcel shipping, the delivery-mode choice and
COD are gone (`V20261108000400`). Printed goods arrive carrying the customer's design, so packing checks only the SKU
and the count: the design check at packing is gone (`V20261108000500`).
The business is now a quote → contract → installments → production-order → receiving → pick-by-carton → truckload
chain (ADR-0010 records the rescope and what it superseded; the business analysis is the kltn-docs repository).

Read this before touching anything. It is short on purpose; it says what is not obvious from the
code, and points at the code for the rest.

---

## 1. Read this first: what has been verified

**The suite runs.** `mvn test` resolves, compiles and executes under Maven; on the integration tip of the rescope it
was about 4,570 tests, and about 5,000 by mid-November (unit, integration against Testcontainers Postgres + Redis, migration upgrade tests,
and the fitness functions); the migration squash of 2026-11-11 removed the ~70 upgrade tests with the path they tested. Earlier versions of this file said it had never run; that was true until the first
Maven-enabled build and is no longer. Do not "restore" the old caution: when a test is red, it is information.

What each layer of checking covers, and what it does not:

| Check | Covers | Does not cover |
|---|---|---|
| `tools/verify.py` — **run it first** | package↔path, module boundaries, `allowedDependencies`, unused imports, `@Scheduled` without `@SchedulerLock`, non-public proxied methods, Flyway version collisions and order, entity↔migration, `@NamedInterface` | anything needing a running context |
| `ModularityTest`, `ArchitectureTest`, `PermissionMatrixTest`, `MessageBundleTest` | module boundaries, layering and base-layer traps, the permission matrix, en/vi error bundles | behaviour |
| unit + integration tests | domain rules, Spring wiring, JPA mapping, SQL, locking | what nobody wrote a test for |
| `tools/db/qa/*.sql` (`RepositorySqlQaTest` in CI, `tools/db/qa/run.sh <db>` by hand) | adversarial SQL against a freshly migrated database with the demo seed: every CHECK / trigger refuses what it should; plus the orphan check | application code |
| `*MigrationUpgradeTest` (write one when a migration changes or drops what holds rows) | a migration run over rows written before it: schema and remaining rows afterwards | the migrations that were not changed |

A green run is evidence, not proof: the failures this stack produces are mostly silent (see §5), and a single-request
happy path passes most of them. Fixtures matter: a test that builds a world the migrations cannot produce proves
nothing, so use `support/` (`DemoData`, `ReferenceRows`, `CartonStationSupport`, …) rather than inventing rows.

### Locally, test what the change touches; CI runs the rest

`build.yml` runs the whole suite on every pull request (6,242 tests, about 25 minutes on 24/11) and a red build blocks
the merge. Running all of it again before every push buys nothing CI does not already give, so locally run only what
bears on the change, then push and let CI cover the rest:

1. `tools/verify.py`, always (under a second).
2. The tests of the classes you changed and the integration test of the flow they sit in, by name pattern, never a
   whole module: `mvn test -Dtest='QuoteService*Test,Quote*IntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false`.
   A new behaviour gets its new test run here too.
3. Plus, by what the change is:

   | Change | Also run |
   |---|---|
   | package, `allowedDependencies`, `@NamedInterface`, a type added to `api` | `ModularityTest,ArchitectureTest` |
   | an endpoint or a permission | `PermissionMatrixTest` |
   | an error code or a message bundle | `MessageBundleTest` |
   | a migration | `RepositorySqlQaTest`, the `*MigrationUpgradeTest` if you wrote one, one integration test of the module |
   | `common/` | `BaseLayerRegressionTest` |

4. The full `mvn test` locally only when the change is cross-cutting (`common/`, a shared `support/` fixture, a
   `contracts` event record, a lock order spanning modules) or to reproduce a red CI run.

CI red is the same as local red: fix it before merging, never merge on "it passed locally". Say which tests you ran
when you report the work, so nobody reads a targeted run as the whole suite.

```bash
PYTHONUTF8=1 python -X utf8 tools/verify.py   # no Maven, no network, under a second
mvn test -Dtest='Foo*Test' -Dsurefire.failIfNoSpecifiedTests=false   # just the tests the change touches
mvn test                                  # everything (needs Docker); CI runs it on every PR
mvn test -Dtest=ModularityTest            # module boundaries only — run after ANY package change
mvn test -Dtest=ArchitectureTest          # 19 layering/convention rules
mvn verify                                # tests + JaCoCo
docker compose up -d                      # postgres, redis, minio, jaeger, mailpit
docker compose --profile app up           # the above plus the application container
```

The Maven wrapper *scripts* are not committed; `.mvn/wrapper/maven-wrapper.properties` pins 3.9.9.
Generate them with `mvn wrapper:wrapper -Dmaven=3.9.9 -DdistributionType=only-script` if you want
`./mvnw`.

---

## 2. What is actually built

All 14 business modules have code; there are no skeletons left. `inventory` is still the **reference module — copy
its shape** — but read the module's `package-info.java` before assuming what it owns, because several were
reshaped by the rescope (ADR-0010).

| Module | Holds |
|---|---|
| `inventory` | stock only as whole LPN cartons, holds and allocations, FIFO, putaway, counts and adjustments, quarantine, ledger |
| `warehouse` | warehouses, zones, bins (capacity in m³, `STAGING`, `QUARANTINE`, `OVERFLOW`), putaway tasks |
| `order` | quotes, sales contracts, orders, delivery batches, shipping-warehouse choice and release, production orders and the workshops of each warehouse, cancellations, return requests |
| `payment` | installments of signed contracts, payment receipts, credit position, settlements, refund records (no money ledger), credit requests (the accountant approves; approving writes the customer's credit through `customer :: api`) |
| `invoicing` | VAT e-invoices drawn up per delivery and issued through an e-invoice provider (kltn-docs 21) |
| `fulfillment` | pick lists, staging, carton check and labelling, shipments, load plans, dispatch (vehicles booked by hand, no carrier), tracking milestones, proof of delivery |
| `procurement` | goods receipts against production orders and return receipts (name kept; purchasing is gone) |
| `product`, `catalog`, `design`, `customer`, `identity`, `chat`, `notification`, `reporting` | as their `package-info` says; `chat` and `reporting` are the smallest, check before assuming a feature exists |
| `common`, `contracts` | the shared base layer and the event records |

The shared base layer in `common/` is finished and deliberately thorough — security, caching,
idempotency, rate limiting, auditing, storage, locking, validation, i18n, the API envelope, the
exception handler. **Do not rebuild any of it inside a module.** `README.md` has the table of what
is there; `docs/adding-a-module.md` §3 has the "use this, not that" list.

Migrations: the schema lives in `src/main/resources/db/migration`. Everything up to 2026-11-11 is ONE file,
`V20261111000000__baseline.sql` (the 270 migrations before it were squashed while every database held demo data only;
its header says how it was made and checked, git history up to `df34c338` keeps the originals), and the demo seed is
one file too, `db/demo/V20261111000001__demo_seed.sql`. `docs/business-design/db-design/schema.dbml`
is generated from the migrated database. Removed features were dropped by migration, with no archive (the VPS data
is rebuilt on deploy, owner decision QD-1); historical enum constants stay. `event_publication` stays unqualified in
`public` because Spring Modulith owns it (the original `V20260901000400` explained why: its entity maps an
unqualified name).

---

## 3. Architecture in one screen

Modular monolith on Spring Boot 3.5 / Spring Modulith 1.4 / Java 21 / PostgreSQL 16.
One database, **one schema per module**, cross-schema references are real foreign keys (ADR-0007,
replacing ADR-0005's plain UUIDs), no cross-schema JOIN.

```
com.stockflow.inventory/
├── package-info.java     @ApplicationModule(allowedDependencies = {"warehouse :: api", "warehouse :: spi", "identity :: api"})
├── api/                  @NamedInterface("api")  ← the ONLY package other modules may import
│   InventoryService, HoldStockCommand, HoldStockResult, StockAvailability, StockReservation, …
└── internal/             invisible to other modules
    ├── controller/       REST controllers + request/response DTOs
    ├── service/          application services, listeners, schedulers · transaction boundary
    ├── repository/       Spring Data repositories, port adapters, entity⇄domain mappers
    ├── entity/           JPA entities — the table mapping and nothing else
    └── domain/           aggregates, value objects, repository PORTS · no Spring, no JPA
```

Three things to internalise:

1. **`api` is a named interface, not a plain package.** Spring Modulith exposes a module's *base*
   package by default and treats nested ones as internal, so `api/package-info.java` carries
   `@NamedInterface("api")` — without it the package is private. This is why every dependency is
   written `"inventory :: api"` and not `"inventory"`. A bare `"inventory"` points at the base
   package, which holds only `package-info.java`.

2. **What belongs in `api` is decided mechanically:** the service interface, plus exactly the types
   appearing in its method signatures, plus what those drag in. Nothing else. `StockPackage` is the
   module's most important class and it is *not* in `api`, because it appears in no signature.
   Handing another module an aggregate lets it call behaviour outside a transaction and outside the
   invariants. `docs/adding-a-module.md` §1 works this through.

3. **`javac` does not enforce any of this.** It is all one jar; every boundary is enforced by
   `ModularityTest` (module boundaries, `allowedDependencies`, cycles) and `ArchitectureTest`
   (layering inside a module, plus the base-layer traps). Those two tests are the architecture.
   Never disable one to unblock a build.

Cross-module communication is either a **direct call** on the `api` interface (synchronous, joins
the caller's transaction) or an **event** from `contracts/` (asynchronous, after commit). Event
records live in `contracts` rather than in the publisher so two modules listening to each other do
not form a cycle.

### Naming

`docs/adding-a-module.md` §2 is the full convention. The short version: a class with a framework
role carries that role as a suffix (`InventoryController`, `StockPackageJpaEntity`,
`OrderRepositoryAdapter`); a value carries none (`StockPackage`, `Quantity`, `StockAvailability`) —
no `...Dto`, no `...Model`. A `Command` and its `Result` share a stem. One word per concept across
migration, domain, api and URL.

### Language

**All identifiers, executable code and javadoc are in English, without exception.** Vietnamese is
correct and expected in exactly two places: `docs/business-design/**` (the business analysis, which
the team and the supervisor read) and the `_vi` i18n bundles / demo seed data. Do not "fix" those
into English, and do not let Vietnamese leak into code.

Javadoc in this codebase explains **why**, not what. When you change behaviour, change the javadoc
that justified the old behaviour — several defects in §5 were found precisely because a comment
claimed something the code no longer did.

---

## 4. The flows, in code

The business analysis is the **kltn-docs** repository (`docs/`: 14 quotation and order, 15 payment, 17 order
management, 03 receipt, 05 putaway, 07 picking, 08 packing, 09 shipping, 20 inventory control, …). It wins over
`docs/business-design/**` here, which is the pre-rescope analysis and carries a "superseded" banner. Learn behaviour
from the code and these notes, not from the old docs. Where the flows live:

### Quotation → contract → order

There is no cart and no checkout (team plan 5-2, 4B-10). A quote is drawn only from a costed **pricing request**
(ADR-0022, decided 2026-12-18): Sales confirm the request (SKUs, cartons, address, batches - frozen from
then on; a line below its SKU's MOQ - the first break of its variant's standard price - is let through only with
`below_moq_note` saying why, owner 18/12/2026), the Production Coordinator confirms the delivery schedule can be met
or returns it (owner 20/12: no route - nothing chosen or stored; refused unless one ACTIVE
warehouse prints every line, `PRICING_REQUEST_NO_WAREHOUSE`), and the Accountant types one base unit cost per line, freight
included, from facts listing every ACTIVE warehouse able to print each line and every ACTIVE warehouse
(`PricingRequestService`, `PricingFeasibilityService`, `PricingCostService`). After the order is CONFIRMED the
coordinator chooses its warehouse, which both prints and ships it, among those printing every line of it (each at one of
its workshops in use), lines in stock included (`WarehousePrintCapability`, 409 `WAREHOUSE_CANNOT_PRINT`, ADR-0023); a confirmed order with no
shipping warehouse is reported to the holders of `sales-order-shipping-warehouses:UPDATE` (FLOW-2, at confirmation and
hourly, `SalesFollowUpService`, owner 21/12), no longer to its salesperson, and the L6 notice asking Sales to choose it
is gone. `QuoteFromPricingRequestService.draw` copies the request's lines and
address into a DRAFT and marks the request QUOTED; Sales then change only prices, plate fees and a surcharge, and a
newer revision (a merge ask absorbed, changes asked) reaches the draft by a rebase. The quote carries no freight of its
own - no origin warehouse, surcharge or SHIPPING_FEE (`tg_quote_no_freight`) - and is sent only while its request is
QUOTED (`quote_send_ready()`); the SKU-level cost sheets of before are CLOSED. Decisions of 19/12/2026: a request
confirmed from a customer's design request and then cancelled (never a superseded revision, never a QUOTED one) opens
that design request again in the same transaction (`QuoteRequests.reopenProject`), so Sales confirm it anew; and the day
"Khuôn lưu đến" is one day for Sales' quote screen and the customer's portal, `PlateFees.keptUntil` - the earliest
keep-until of the sets the SKU prints with (`PlateFeeRule.keptUntil`). The customer accepts it;
`QuoteService.accept` checks, under the quote's row lock, the version the customer
saw, the validity and the payment term, and `convert` calls `OrderServiceImpl.placeQuotedOrder` in the same
transaction: a DRAFT order that holds nothing, with a request id derived from the quote, so a second call returns the
same order. `SalesContracts` (`order/internal/service/`) draws the contract up for that order (delivery batches,
payment plan, free sample rounds), sends it and records it signed; the installments live in `payment`. A new draft's
delivery schedule starts from the pricing request's batches (owner 21/12/2026, `ContractTerms.requestedSchedule`: each
line's cartons per batch, the day asked as the window) while the request still describes the order exactly, else one
batch as before; a draft's `ContractView.requestedBatchCount` lets the back office warn when Sales change the number of
batches - a warning only, nothing is refused. Money reaches
the order as an event: `PaymentEventListener` (`@ApplicationModuleListener`) takes `PaymentReceiptRecorded` /
`PaymentReceiptVoided`, because a receipt the accountant recorded must not wait for, or be rolled back by, what the
order does next. `accept` does not convert: `convert` is Sales' own step afterwards. Sending a contract checks the credit its plan asks
for (what it pays after delivery, against the limit and anything overdue; 15 BR-11 as changed on 2026-11-26): a failed
check does not send it - it stays DRAFT with `sales_contract.credit_review = PENDING` and a row of
`ordering.contract_credit_review` keeping the figures, locked against edits, until accounting
(`sales-order-credit-holds:APPROVE`, four eyes) approves it with a note - sent at once, as the Sales account that asked
- or refuses it with a reason - Sales' draft again; Sales may withdraw it, and cancelling the contract withdraws it.
At signing an order takes one of three routes to
CONFIRMED (`Order.contractSigned`, `confirmByInstallments`, `approveCredit`): payment due at signing, so
PENDING_PAYMENT until the receipts pay those installments; nothing due at signing, so CONFIRMED at once; or a failed
credit check, so ON_HOLD(CREDIT) until it is approved, then the same rule. A contract approved before sending is not
held for a check that still fails but is no worse than approved (`ContractCreditFigures.noWorseThan`; the check names
the approval in `order_credit_check.pre_send_review_id`). A void the accountant agreed to puts a
confirmed order ON_HOLD (15 BR-07, BR-13). There is no money ledger and no "payment failed" event: an order has no money of
its own, only its contract's installments. Money that must share a transaction (a cancellation's settlement, the
handover's check) is a direct call through `payment :: api`.

Spring Modulith's **event publication registry** replaces the transactional outbox: an event a listener failed to
process stays in `event_publication` and is retried (migration `V20260901000400`).

**Receipts from the bank (SePay, credit plan part C; `docs/bank-feed-sepay.md`).** `BankTransactionService` keeps every
incoming transfer SePay's webhook reports (`payment.bank_transaction`, once per SePay id and bank reference), then, in
short transactions, records a receipt through `PaymentReceiptService.record` when the content
names exactly one payable installment for no more than it owes; anything else waits for the Accountant (`NEEDS_REVIEW`).
Lock order: the transfer's row, then what `record` takes. The receipt's recorder is the DISABLED system user
`BankFeedUser`; a nightly catch-up reads SePay's API v2 for what the webhook missed. Money going out is kept too (owner
decision 2026-12-05, the bank ledger `Sổ dòng tiền`, `docs/bank-feed-sepay.md`): `direction = OUT`, matched by
`BankRefundMatcher` to the refund record with the same reference (BR-03 spelling) and amount, else NEEDS_REVIEW /
`NO_REFUND_MATCHED`; every reading of incoming money asks for direction IN, and a refund's record and void lock the
matching transfer's row before the order. `BankLedger` (pure) works the balance from the opening the Accountant types.

**VAT rate periods are the Accountant's** (owner 21/12/2026, `TaxRatePeriodService`, `/api/v1/tax-rate-periods`,
`sales-tax-rate-periods`, V20270421009800): a temporary rate of a tax class over its own (`TaxRates.onDay`), kept on a
screen rather than in a migration. A period is added, changed or removed only before
its first day - one that has started is read only, so what was drawn at a day's rate keeps it; two periods of a class
never share a day (checked first by the service, `ex_tax_rate_period_overlap` decides a race). Nothing caches the rates.

**The plate price list is the Sales Manager's** (owner 23/12/2026, `PlatePriceService`, `/api/v1/plate-prices`,
`sales-plate-prices`, V20270422000530-550): the price of ONE plate by print method, optionally by print product type
(the type's row wins over the general one). Nobody types a plate's cost at a design approval or a remake: a set is born
at price x plates (`PlatePricing.atBirth`), or with no cost when the list has none - nothing is refused, the Sales
Managers are told (`PlatePriceMissing`) and its quote waits (`PLATE_COST_MISSING`). Saving a price moves only the sets
nobody pays yet (`PlateSet.waitsForPrice` / `followsPriceList`); a set corrected by hand leaves the list; a quote sent
keeps the plates and prices it was sent with. Everything after the save runs after its commit, each step in its own
transaction, because a birth takes the locks the other way round: `PlatePriceSaved` -> `takePrice` (plate locks) ->
`PlateCostsChanged` -> `followPlateCosts` (draft quotes' rows, nothing after them), which adds or moves the plate fee of
a draft and its version. Sales read the plate work (what is made, how many, at what price: `PlateWorks`) on the pricing
request, the quote and its price review.

### Holding an order's stock — what still justifies the single transaction

When the coordinator (or the system, from the quote) chooses the shipping warehouse, `ShippingWarehouseService.choose` holds the order's stock there, one
`@Transactional` method (ADR-0010 says why the in-transaction design survived the rescope):

```
1. the order row FOR UPDATE
2. inventory.prepareReservation(skus)   ← SKU advisory locks, sorted
3. for each line still short:
      inventory.holdAtWarehouse(HoldStockCommand(deterministic requestId, ...))   ← whole cartons, what is there
      order.holdMore(lineId, result.reservationIds())   ← ALL ids, not the first
4. repository.save(order)
```

`holdAtWarehouse` is a **plain Java call inside this transaction**: if the order fails to persist, the hold rolls
back with it. Holds are SKU-level (`SkuReservation`, no bin) and have **no deadline**; a shortage is not refused, it
is shown per delivery batch and topped up when goods are put away (`topUpWaiting`). **A hold counts cartons, of one
count** (ADR-0011 step 3c, V20261231000500): `stock_reservation.cartons` and `units_per_carton` (the order line's
`units_per_carton`, carried in by `HoldStockCommand`), no `quantity`. It is promised, covered and later allocated from
cartons whose `stock_package.nominal_qty` is that count only - a free carton of another count is not a candidate, so
units-ATP of a SKU with cartons of two counts can be above what one line may hold. `check_sku_reservation_covered`
says the same per (SKU, count), over the system and at the hold's warehouse. Other modules still read units
(`HoldView.quantity`, `OrderHold`, `SkuHoldCover`, `availableToPromise*`, the events): derived, cartons times count;
a unit-taking entry point (`shrinkHold`) refuses a figure that is not a whole number of the hold's cartons. A hold of a delivery-scheduled
order is recorded per batch (`DeliveryBatchRecords`), so a batch is released with exactly its own holds.
`reservationIds()` returns every id: a line held from several cartons has several holds, and keeping only the first
would strand the rest. Deterministic request ids make a retry converge on the same holds.

`OrderReleaseService.release` (or task creation) then allocates: SKU locks (sorted) → the order's holds `FOR UPDATE` →
`StockAllocator.plan` over projections → the planned cartons `FOR UPDATE` in one call, in id order, each once
(`StockPackageRepository.findAllByIdForUpdate` refreshes, or the pessimistic lock would be decorative) →
`StockPackage.allocate`; the order line swaps its hold ids for the allocation ids. A reallocation locks the short
hold's carton and the new one in that same call. **The carton is the stock** (ADR-0011 step 3d, V20261231000600):
`inventory.stock_item`, `on_hand` and `reserved` are gone; a carton in stock carries its `stock_status`, `lot_id` and
FIFO `received_at`, and it is taken exactly while a HELD allocation names it (`stock_reservation.stock_package_id`).
A double allocation is stopped three times: the SKU advisory lock every allocator takes, the carton's row lock with
refresh, and `uk_stock_reservation_live_carton`.
The plan gives **whole sealed LPN cartons only**, N of them **of the hold's count**, FIFO by the **day** of
`received_at` (Vietnam time, undated last) for every SKU, and among one day's cartons the nearest to the walk on the
warehouse map (`WalkingRoutes`, decided 2026-11-29) — there is no expiry, no FEFO, no loose or opened stock (kltn-docs
01 BR-17, 07 BR-03; team plan 5-1, 4C-2). A pick task's route is `GET /fulfillment/tasks/{id}/route`, putaway's walk. A carton of another count is never taken, larger or smaller, and smaller ones are not added up
(until step 3c the plan counted units and skipped a carton larger than what was still needed). Allocations are
`stock_reservation` rows with `allocated_from_id`, each **one carton** (`ck_stock_reservation_kind`) of a free AVAILABLE
carton of its count, never one in a staging area (`tg_stock_reservation_carton`, which locks the carton before reading it); a pick line consumes exactly one. A delivery-scheduled order is released one batch at a time (17 BR-29).

There are no expiring reservations and no sweeper: the manual reservation endpoint, `InventoryService.reserve` and
`ReservationSweeper` with its TTL are removed (V20261117000300 closes leftover expiring holds and drops `inventory-reservations:CREATE`; `expires_at` itself went with V20261231000500). Stock is held
only for a signed contract's order and allocated at release. The whole-carton rule needs no statement any more: a carton has no
quantity, so nothing can take part of one (a request naming no carton is still `STOCK_NOT_IN_CARTON`). What is stated
twice, in `StockPackage` and in the table, is the carton's own state: a stock status exactly while `IN_STOCK`
(`ck_stock_package_stock_status`), a lot once it has been in stock and lot and FIFO date frozen
(`ck_stock_package_lot`, `tg_stock_package_transition`), and a held carton stays AVAILABLE
(`tg_stock_package_held_available`, deferred to commit). A carton that comes back is given its stock status by what
brings it back: a put-back AVAILABLE, a damaged or returned carton QUARANTINE, a LOST one found AVAILABLE unless it
stands in a quarantine area.

### Production orders and receiving

Stock the business does not have is not bought: **production orders** the Production Coordinator draws up and sends
(`ProductionOrderService`, `order/internal/service/`; DRAFT → SENT, no approval step since 2026-11-20, kltn-docs 17
BR-23; `PENDING_APPROVAL` and `approved_*` are history) are printed at one workshop of the order's own warehouse
(`workshop_id`, `receiving_warehouse_id`, ADR-0023), for what a delivery batch lacks after the stock held for it, what
its production orders still bring and what they brought that is not put away yet (`ProductionCartons`). While
the warehouse has one workshop in use nothing is chosen: one production order per batch, all it lacks. With several, the
coordinator names the workshop, the lines and the cartons (`WorkshopChoice`, 409 `WORKSHOP_CHOICE_REQUIRED`; the system
suggests nothing, `WorkshopOptionsService` only shows facts) and a batch may take several production orders: what the
others bring is subtracted under the order's lock, so no carton is made twice. An order moved to another warehouse takes
its drafts to the only workshop there, else they are cancelled and named (`Coverage.cancelledProductionOrders`).
Sending checks again that the warehouse and the workshop are ACTIVE and that the workshop prints every line
(`tg_production_order_printable`), and copies the workshop's name; nothing
leaves the system, no e-mail and no public file link. The Sales Manager is told of each one sent
(`production-order-sends:READ`). The order waits `AWAITING_STOCK` / `IN_PRODUCTION`. The print sample rounds
(`ProductionSampleService`), the schedule and the delay alerts are in the same module. Every write locks the sales order
first and the production order after it. Sending one (`ProductionOrderService.send`: print files checked and the slip
drawn with no lock held, then the capacity board's warning when the warehouse's projected free room turns negative,
kltn-docs 06 §4.6, C42) takes one more lock, last:

```
customer_order → production_order → warehouse-capacity:<warehouseId> advisory lock   (sending only)
```

**A handover opens the receipt** (owner 22/12/2026, V20270422000500; design
`docs/superpowers/specs/2026-12-22-warehouse-prints-and-handover-design.md`). When
cartons are finished the Production Coordinator hands them over (`GoodsReceipts.handOver`, `POST
/goods-receipts/production/handovers`, `production-handovers:CREATE`, which no warehouse role holds): a DRAFT receipt
with no counted line, its cartons per line in `ordering.production_order_receipt_line` (append-only). The warehouse
counts that many at most (409 `RECEIPT_EXCEEDS_HANDOVER`; more cartons need another handover); what it counts short is
to be made again, and the coordinator is told at the confirmation, or when the warehouse cancels the receipt (none
counted), unless the production order is over by then. The four figures of a line are ordered, awaited (handed over on
DRAFT receipts), received, and what remains (`ProductionOrderLabels`; summed per workshop, over what was sent and is not
over, by `GET /workshops/progress`, whose SQL states the same definitions). A line's room is one rule,
`ordering.production_line_committed_cartons`: a DRAFT handover counts for what was handed over, every other live receipt
for what was counted; stated again in the service under the production order's lock. The coordinator takes a handover
back only before a line is counted (`handover-withdrawal`, `HANDOVER_COUNTING_STARTED`); after that the warehouse
cancels the receipt. A sales order cancelled, or its rest closed, while a draft is open stops the production order when
the last draft is settled. `POST /goods-receipts/production` (a draft the warehouse starts itself) stays until the
warehouse app counts handovers, and takes from the same room.

Goods come back printed, in cartons, and are received against the production order: `GoodsReceiptServiceImpl`
(`procurement`) works through `order :: api` `ProductionOrderReceiving`. A receipt takes whole cartons of each line's
standard count, in the production order's lot, never more than the line orders on all its live receipts (03 BR-02), so
nothing waits for approval. Cartons are labelled while a DRAFT receipt is counted (`replaceLines` →
`InventoryService.countReceivingPackages`, which reconciles the line's RECEIVING cartons through the pure
`ReceivingPackagePlan`: new → LPN, listed → recount, missing → VOID). A count is a moment, not a figure:
`stock_package.counted_at` (NULL while a carton is only labelled; ADR-0011 step 3a, V20261231000300), and the units a
carton stands for are its `nominal_qty`, nowhere else. `confirm` is one transaction that makes the
cartons INBOUND stock, advances the production order and sends events after commit. There is no QC step (03 BR-07)
and no purchase order any more. Lock order, everywhere:

```
customer_order → production_order → goods receipt FOR UPDATE → SKU advisory locks (sorted) → stock_package FOR UPDATE (id order)
```

Nothing is locked after a carton: it is the last link of every chain (the stock rows went with step 3d). Cartons move and change status whole, a list of LPNs per call (`moveStockPackages` / `reclassifyStockPackages`). A
ledger line is the one carton it is about (`stock_movement.stock_package_id`, NOT NULL; ADR-0011 steps 2 and 3b) and
keeps no quantity: its units are that carton's `nominal_qty`, read through a join by whoever sums the ledger
(`StockLedgerTotalsAdapter`, the lot trace, `tools/db/stock_ledger_balance.sql`). `movement_type` with
`from_location_code` / `to_location_code` says whether it arrived, moved or left - there is no carton "side". The
ledger lines of loose stock went with `V20261231000400`, and a putaway task without a carton cannot exist
(`ck_putaway_task_source`). `LpnSequence.reserve` is `REQUIRES_NEW` so a sequence row held until
commit cannot deadlock two receipts; it draws a line's LPNs as one block. Gaps in LPNs are the accepted price.
Looking cartons up is `StockPackageLookup` (`/inventory/stock-packages/...`), one SQL statement per kind of fact. There
is deliberately no endpoint to mark a carton LOST or found: that writes stock off, so it is only an approved count's
adjustment.

### Putaway

One task per carton, put away whole (05 BR-08). The task aggregate (`PutawayTask`) lives in `warehouse` behind
`warehouse :: api`; `PutawayTaskCreator` opens tasks when a receipt is confirmed, or when a warehouse manager releases a
carton from quarantine (4D-1); `PutawayService.confirm` moves the carton in one `@Transactional` method. Candidates are
usable bins flagged `is_putaway_target`, ranked by the pure `PutawayRanker`; a bin must fit the carton and **a trial
packing must place it** (`BinPacker`, owner decision 2026-12-04), else it goes to `OVERFLOW`. The packing places every
carton - those standing in the bin, those putaway trips hold a place for, and the new ones - upright, turned only when
`rotatable`, `stockflow.inventory.bin-packing.clearance-mm` (10) apart and from the walls (none vertically), each wholly
on the floor or on tops at one height, any SKU on any other. Summed volume no longer decides room (it said ten 0.1 m³
cartons fit a 1 m³ bin holding six); free volume only orders and shows the bins. `BinStranding` judges a resized bin
the same way. The same packing is drawn in 3D, read only: `GET /putaway-tasks/{id}/suggestions/{code}/packing` (the
task's carton as INCOMING, `refusal` from `PutawayRanker.refusal` itself) and
`GET /inventory/stock-packages/bin-packing?locationCode=`; positions are never stored. **An area has no capacity** (kltn-docs 06 BR-19, decided 2026-11-13): only a
bin has a volume, so capacity is bins only; cartons standing in an area still count as occupied.

```
lock order: task row → bin advisory lock (putaway-bin:<code>) → SKU advisory lock → stock_package FOR UPDATE
```

The bin lock exists because only putaway checks bin capacity and occupancy is bin-wide across SKUs. Confirmation is
synchronous on purpose (a 200 means the goods are in the bin). Each task that becomes DONE publishes `PutawayCompleted`;
`procurement`'s `PutawayCompletedListener` calls `GoodsReceipt.closeIfPutAway` under `findByIdForUpdate`, and putting
goods away tops up the orders waiting for stock (above). Loose tasks are history: V20261111000110 boxed all loose stock.

A `QUARANTINE_RELEASE` task names no receipt (`ck_putaway_task_source`), so where its carton came back from is read from
the carton's own ledger, never from its SKU (`ReturnedCartonOrigins`, `ReturnOriginSearch`): a stay in quarantine begins
with the latest line into QUARANTINE that is a return receipt's (`GOODS_RECEIPT`, its id, `order_id`) or came from
another status; the task's stay is the one begun at or before its `PUTAWAY_TASK` line (now, while open). The receipt is
named by `procurement` (`inventory :: spi` `ReturnReceiptReferences`), the shipment's case by `order` (`inventory :: api`
`ReturnedShipmentCases`), both optional. `PutawayTaskResponse.returnOrigin` carries it; the quarantine works one return
at a time from `GET /inventory/stock-packages/quarantine-returns`, and `POST …/{lpn}/quarantine-release?returnReceiptId=`
refuses a carton whose stay did not begin on that receipt (409 `STOCK_PACKAGE_NOT_IN_RETURN`).

### Picking, only by LPN — through `inventory :: consumption`

`PickListService.confirm` (`fulfillment/internal/service/`), one `@Transactional` method:

```
1. lockPick           ← SELECT … FOR UPDATE on fulfillment.pick. ALWAYS first: pick, then carton,
                        never the reverse (cancelling an order locks cartons in its own transaction
                        and touches the pick only later, in the OrderCancelled listener)
2. scope + assignee   ← WarehouseScope.requireWarehouse(pick.warehouseId), then only the assignee
3. PickList.confirm   ← domain: location, then the line's own LPN only (07 BR-10); no quantity, the carton is whole (BR-04); same scan again = done
4. PickConsumption    ← inventory, same transaction: consumeForPick reads the hold's carton unlocked, takes the SKU lock, locks the
                        carton and reads the hold again: hold → CONSUMED and carton IN_STOCK → CONSUMED in one step,
                        one stock_movement(PICK, PICK_LINE) row, StockDeducted published. Idempotent per pick line
                        (the ledger row is looked up first; uk_stock_movement_pick_line is the last defence)
```

`PickConsumption` lives in `inventory/consumption/`, a second named interface next to `api`; only `fulfillment` lists
`"inventory :: consumption"` (`InventoryConsumptionBoundaryTest` pins that): deducting stock is not something any
module may do. A short pick is per carton with a reason (`NOT_FOUND` / `DAMAGED`): the line SHORT, the order ON_HOLD, a
blind count of the carton. Damage is handled whole, by carton (short pick, the check station's removal into quarantine,
a quarantined carton released or written off); the unit-level damage report went with 5-6. A carton picked for an order
cancelled afterwards goes back whole, scanned by LPN (`POST /fulfillment/tasks/{id}/pick-lines/{lineId}/put-back`).

**The staging area (4C-5; 07 §4.3; 20 §4.9).** A task has a `destination`, chosen while it is PENDING (as is its
assignee): `DISPATCH` deducts each carton at the scan; `STAGING` calls `PickConsumption.stage` instead — the carton moves
whole to the task's staging area with its allocation still HELD, the line is STAGED and the task completes STAGED. The
warehouse manager moves the whole task to dispatch (`POST /fulfillment/tasks/{id}/dispatch-transfer`, refused while
the order is ON_HOLD): one bulk `consumeStaged` for every staged line (SKU locks sorted, then the cartons in id order); a carton
no longer IN_STOCK in the staging area is refused, not shipped. Stock in a STAGING area is out of ATP, never allocated,
never moved by hand (`StockOperationsServiceImpl.requireMovableBetween`, `tg_stock_movement_staging`), and written
down by a count or an adjustment but never up. Lock order of the move to dispatch: pick → order → SKU locks →
cartons. A top-up (`POST …/top-up`) plans lines for holds no line has yet, in the same task.

`POST /api/v1/inventory/reservations/{reservationId}/consumption` still exists for operations and runs the same
implementation; nothing in the repo calls it — picking never goes over HTTP.

### Carton check and labelling (4C-6)

The LPN carton is the shipping carton (08 BR-02): nothing is packed again, and the design is not checked (printed goods
arrive carrying it). `CartonCheckService` works a task's `fulfillment.pack` row as the check session (`PENDING →
IN_PROGRESS → COMPLETED`, `CANCELLED`) and one `fulfillment.package` row per PICKED pick line as its carton (`TO_CHECK →
LABELED`, or `REMOVED`; `CHECKED` only for a carton scanned by the mobile app of before); the rules are on the pure
`CartonCheck`. Labelling takes the SKU's carton spec (`InventoryControlService.cartonSpec`) and volumetric weight; no
label locks the order any more (LC-KHOA2-0212). **Nobody scans a carton to check it** (XUAT3-KT, 04/12/2026): starting
issues the labels, `POST /tasks/{id}/print-set` prints them as ONE PDF (the labels to stick on the cartons, nothing else; the "In toàn bộ" / "Phiếu nhãn thùng" sheet and `GET /tasks/{id}/packing-sheet` were removed 05/12/2026) and
records it (`fulfillment.pack_print_set`, and `label_printed_version/at/by` on each carton), and "Đã kiểm thùng"
(`packing-completion`) is refused until the set was printed once (`PACK_PRINT_SET_NOT_PRINTED`) and the current version of
every unshipped carton's label was (`LABEL_REPRINT_NEEDED`; a reprint or an address change raises the version past what
was printed). Completion then makes the cartons LABELED - `checked_at/by` set by it - and one shipment. "Thử quét"
(`GET /tasks/{id}/scan-preview`, `ScanPreviews`) says what a code is and writes nothing. The scan endpoints
(`carton-checks`, `carton-label-scans`) stay only until the mobile app stops calling them. A carton removed
as damaged goes whole into a QUARANTINE area (`PickConsumption.putBackToQuarantine`). The repack station (parcels, kits,
`package_line`) went with 4C-7. The warehouse manager may cancel a READY_TO_DISPATCH shipment out of any plan or load
(`POST /fulfillment/shipments/{id}/cancellation`, RTM-RTDCANCEL): its cartons are REMOVED (DAMAGED to quarantine,
`SHIPMENT_CANCELLED` back to a bin), the order goes ON_HOLD(INVENTORY), and a COMPLETED session goes back to
IN_PROGRESS - the one way out of COMPLETED. Each removed line is reallocated on its own (`pick_line.replaces_line_id`
names the line a replacement replaces); the hold stays while the replacements are picked and checked - the station
accepts that held (or PACKED) order for that session only - and completing it in full resolves the hold back to PACKED
and makes the new shipment.

### Shipping a full truckload, declared by hand

Every order ships as a full truckload through a load plan (`LoadPlanService`: plan row → shipments → dispatch loads, in
that order); parcel carriers, delivery-mode choice and COD are gone. **The system talks to no carrier** (owner decision
2026-12-02, `V20270206000120`): the warehouse books a vehicle outside the system and records it on the load
(`POST /fulfillment/loads/{id}/booking`: plate, driver's name and phone and the agreed price excluding VAT, all required,
and an optional note - **no carrier is named**: the catalogue, `carrier_id` and the carrier permissions went with
`V20270317000100`, decisions NC-1 ... NC-6, 04/12/2026). The booking answers with the plan vehicle's type, cargo box
(mm) and payload (`vehicle`, read-only: changed by "Đổi loại xe" in the plan). **The waybill number is the system's**
(09 BR-23): `Waybills.issue` makes it at the booking, once - `<company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence of
that warehouse that day>-<Luhn digit of the date and sequence>`, e.g. `SFC-HAN-261204-007-7` (`WaybillNumber`; company =
`stockflow.fulfillment.waybill.company-code`, default `SFC`) - from one counter row per (warehouse, Vietnam day) that the
booking's `INSERT ... ON CONFLICT DO UPDATE ... RETURNING` locks until it ends (never `max() + 1`), with
`uk_dispatch_load_waybill` (system-wide, live loads) as the last word. A booking made again keeps the number; a cancelled
booking voids it (the cancelled booking keeps it in `load_booking_cancellation`; the counter never goes back, so it is never reused) and the next booking has a new one; there is no history of waybill changes (the `waybill_change` table is dropped, RP-VANDON); a load booked before the
rule has none and gets one when booked again (the migration gave the live ones theirs). Nothing types or corrects it
(no `PUT .../waybill`, no `fulfillment-waybill-corrections`); a number in this layout typed in the loads' search or read
by "Thử quét" must carry the right check digit (400 `WAYBILL_CHECK_DIGIT_INVALID`). The template file import
(`/fulfillment/waybill-imports`, permission code kept) books vehicles in bulk: load code, plate, driver, phone and price per
line, no waybill column. The handover still needs the number (09 BR-23). The printed manifest is "BIÊN BẢN BÀN GIAO VẬN
CHUYỂN" with the waybill as a barcode and the boxes of the warehouse and the driver; the 02-VT's "bộ phận" is "Xe <plate>";
the customer sees the plate and the waybill number only. After the vehicle left, the warehouse manager types the milestones the carrier told them (`PICKED_UP`,
`IN_TRANSIT`, once each, append-only, `fulfillment-tracking-milestones:UPDATE`) and records each shipment's outcome by
hand. There is no carrier API, webhook, carrier event list, delivery outcome file, trip budget or overrun approval;
old rows the integration wrote keep their historical values (`shipment_event.source` CARRIER_WEBHOOK,
POD files and milestones with no recorder).

**Calculating a plan that has vehicles is shown first (XEP-THU, 2026-12-04).** `POST /fulfillment/load-plans/{id}/previews`
(and `.../vehicles/{seq}/previews`) run the planner and keep its answer in `fulfillment.load_plan_preview` without
writing the plan: a rolled-back first step (with new inputs it runs `applyInputs` and its carton re-measures, then
rolls them back), the search with **no transaction**, a short step that re-checks the version and stores the preview
(never `store.save`, never the plan's row lock). `.../previews/{previewId}/acceptance` applies the stored answer through
the same domain methods the direct path uses, in one transaction, in this lock order: the orders' tasks (inputs preview
only), the plan row with `expectedVersion`, then `base_version == version` (else `LOAD_PLAN_PREVIEW_STALE`). Only the
preview's creator accepts it, within `stockflow.fulfillment.load-planning.preview-ttl` (PT30M); an hourly job deletes
the expired. `/calculation`, `/vehicles/{seq}/recalculation` and `PUT /inputs` still store at once (owner answer XT-6).

**A vehicle leaves by its documents, not by scanning** (decisions XUAT4-XEP / XUAT4-TICK / XUAT5-GOLO, 04/12/2026): there is
no "start loading" step and nobody scans a parcel onto a vehicle - it carries what its plan placed on it. A booked vehicle
(`VEHICLE_BOOKED`) with its driver, plate and waybill number gets its pack printed, ONE PDF
(`POST /loads/{id}/document-pack`, `DocumentPackService`): a phiếu xuất kho 02-VT per order, the manifest, a delivery note
per shipment, the loading sheet. The print is a row (`dispatch_load_document_print` + items) holding the SHA-256 of what the
paper says (`HandoverDocuments.hash`: shipments, parcels placed here, delivery addresses, driver, plate, waybill number - not
label versions); the pack is *current* while the load still hashes to it, else `LOAD_DOCUMENTS_OUTDATED` and it is printed
again. `POST /loads/{id}/handover` takes `printId` and the key of every document ticked and does, in ONE transaction, what
`startLoading` did (partial-shipment check, `loading_started_at`, `LeftBehindParcels.splitOff` BEFORE the shipments are read)
and then hands the vehicle over as before; `package_count` is the parcels placed, `carrier_representative` / `signature_ref`
stay null. The order locks (no cancel, no address change) at the first vehicle carrying it handed over
(`Order.recordGoodsLeft`), not at a scan. "Gỡ lô khỏi xe" (`POST /loads/{id}/shipment-removals`) takes shipments off a booked
vehicle with the controlled cancel's own pieces (`removal`, a layout calculated with no transaction open,
`PlanVehicles.removeFromVehicle`, `requireRestOfOrdersCarried`) but without cancelling the vehicle. "Thử quét" at a load is
`GET /loads/{id}/scan-preview` (writes nothing). `LOADING`, the scan / unload / controlled-cancel endpoints and
`loading-start` stay for the vehicles that were scanned before the change, until they are removed.

### Cycle count — by carton, a thin document over the adjustment (SCRUM-146, 4C-3)

The count lives in `inventory`: aggregate `CycleCount` (`PLANNED → IN_PROGRESS → COMPLETED`, `CANCELLED`)
with one line per LPN carton (`CountSlot`), planning in `CycleCountService`, counting and submission in
`CycleCountCountingService`. A carton is scanned present or marked not found — never a quantity (20 BR-14), and the
line stores exactly that: `booked` and `found`, no units; an adjustment stores a `direction` (WRITE_OFF | RESTOCK), no
delta (ADR-0011, V20261231000100). "booked" is
read from the carton under its lock when the line is counted, so nothing is frozen while people count. `submit` is one
`@Transactional` method: count row `FOR UPDATE` → SKU advisory locks in sorted order → cartons `FOR UPDATE` → every
counted line judged again (BR-09, else `CYCLE_COUNT_STALE` rolls the whole submission back) → `COMPLETED` →
`StockOperations.requestCountVariance` per differing line: one pending `COUNT_VARIANCE` of the whole carton. At most 500
lines (BR-12). Nothing posts here: approval is the adjustment's own `PENDING_APPROVAL → POSTED`. A carton on an open count,
with a pending `COUNT_VARIANCE`, or with an adjustment asked by hand still pending is busy (`CountBusy`, one predicate
for `claim`; short picks reuse a count through `findHolding`). A blind counter learns the books neither from the view nor
from a refusal (BR-07).

### Returns

Goods that come back never go straight into stock. A return receipt (`ReturnReceiptService`,
`/api/v1/goods-receipts/returns`, 4D-2) is opened for one shipment the carrier returned or one approved return request;
it shares `procurement.goods_receipts` but is its own aggregate (`ReturnReceipt`, with
`@SQLRestriction("receipt_type = 'RETURN'")`; `GoodsReceiptJpaEntity` excludes those rows). Since Part 7
(`V20270401000200`, plan-giao D5) **every carton that comes back goes into a QUARANTINE area**: a shipment's receipt is
against a DELIVERY_FAILED shipment (every carton, `source` FAILED_SHIPMENT; confirming the receipt is what makes the
shipment RETURNED, through `fulfillment :: api` `ShipmentReturns`, before the receipt's lock - nobody records "RETURNED" by
hand any more), a RETURNED one (a later trip), or a DELIVERED_WITH_EXCEPTIONS one (only its cartons whose current outcome
is REFUSED, `source` REFUSED_CARTON; the shipment's status never moves) - `ShippedCartons.comingBack`,
`check_return_receipt_carton`. The way back to the DISPATCH area a carton left from (`V20270211000200`, team decision
2026-12-02, `fulfillment.pick.dispatch_location_code`, putaway source `CARRIER_RETURN`) is kept only by receipts opened
before Part 7. Cartons are scanned by LPN and checked against `fulfillment :: api` `ShipmentCartons`. Confirming is one transaction: receipt
`FOR UPDATE` → `CartonReturns.receive` (SKU locks → cartons; each carton CONSUMED → IN_STOCK sealed, in its own lot,
QUARANTINE or AVAILABLE as above) → receipt `CLOSED` → `ReturnedGoodsReceived` after commit. A warehouse manager then
releases a quarantined carton to putaway or writes it off (4D-1).

A return request (`ReturnRequestService`, 4D-3) is approved on its photos and its goods always come back (17 BR-18):
`REQUESTED → AWAITING_RETURN →` (receipt confirmed) `RECEIVED → SETTLEMENT_PENDING → RESOLVED`; `ReturnedGoodsListener`
takes the receipt event after commit, idempotent on the receipt id. No QC, no replacement order, no credit: Sales
propose a refund per line, a second person approves, and `PaymentService.settleReturn` settles it in the same
transaction as an `order_settlement` of kind `GOODS_RETURNED`; the accountant records refunds (4B-9), and each record
publishes `OrderRefundRecorded`.

### A shipment that comes back (RTM-RETURNED; WF-05 decisions Q-2, Q-3, Q-7, Q-12; redelivery spec PR 1)

**Since P7a (V20270401000100; 17 §4.15, §5.7; GT-1 ... GT-9, GT-30) a case is opened at the failure.** A shipment
recorded `DELIVERY_FAILED` - by its driver, on their behalf, or by a correction - opens its case OPEN at once
(`FailureCaseLifecycle`, called by `OrderServiceImpl` after the order's rows are written), `legacy = false`, with
`first_failed_on` and `reply_due_on` (+ the contract's reply days; never reset). Sales decide it with
`POST /orders/{id}/delivery-failures/{caseId}/decisions` (`DeliveryFailureService.decide`): `faultGroup` CUSTOMER /
SELLER, a basis note and one of REDELIVER_SEPARATE / REDELIVER_WITH_NEXT_BATCH / REDELIVER_NEW_ADDRESS (goods back
first), HOLD_FOR_CUSTOMER (→ AWAITING_CUSTOMER, no deadline) or TERMINATE (customer's fault; NOTICE after
`reply_due_on`; the D58 termination closes the rest). Each decision is a row of `delivery_failure_decision`. **The
redelivery fee is the Accountant's to enter** (owner 18/12/2026, V20270421006100): Sales decide with no amount; a
redelivery of the customer's fault under a contract printing the clause expects one (`fee_expected`, fixed at the
decision; the Accountant is told, `CustomerFaultFeeAwaited`), and the Accountant enters it once, 0 allowed
(`POST .../decisions/{decisionId}/fee`, `sales-redelivery-fees:CREATE`; worklist `GET /orders/delivery-failures/fees-pending`;
`fee_entered_by/at`, moved once, `check_delivery_failure_decision`). The FAILED_TRIP_FEE item (named by the decision, 15
BR-35) opens at that entry, never by `TripFee`; nothing in the redelivery waits for it, and a fee entered after its trip
delivered goes on the next goods invoice. A decision withdrawn before its fee was entered charges nothing. A redelivery is carried out by the D58 machinery below (release alone or with the batch, pick, check,
handover) but the case stays REDELIVERY until the new shipment's result: delivered (with or without exceptions) →
REDELIVERED; failed → the same case OPEN again about that shipment (`failed_shipment_id`, GT-30). A decision is
withdrawn only before its release (`.../decisions/{id}/withdrawal`); since GT-44 (owner 14/12/2026) that cancels the fee
item it charged in the same transaction (`RedeliveryFees.cancelWithdrawn`): unpaid, no longer owed; paid, what was paid
is a `customer_payable` of source FEE_CANCELLED (`fee_installment_id`, V20270402000800) - refund or credit as any
payable - and the fee is never invoiced (`DeliveryFailureDecision.feeCancelled`, `tg_einvoice_redelivery_fee_once`
refuses a CANCELLED item). A decision the system withdraws (missed ride, `withdrawn_by` NULL) keeps its fee. Every GT case not closed holds later batches
back (`OrderReleaseService.caseAwaitsSales`) and the ordinary closure of the rest. Events for P8:
`DeliveryFailureDecided`, `HoldForCustomerDecided`, `FailedDeliveryTerminated`. The rows written before are `legacy`:
read only, their fee refunds still work; the D58 `/redelivery`, `/redelivery-withdrawal` and `/cancellation`
endpoints are gone. What follows describes the D58 path those rows took.

**An address change after signing takes effect at once; its surcharge is the Accountant's** (owner 18/12/2026,
V20270421006200). `PUT /orders/{id}/shipping-address` carries no amount (the consent message or appendix evidence stays
as it was); the `order_address_change` row of a signed order is written with its surcharge pending and the Accountant is
told (`CustomerFaultFeeAwaited`). The Accountant enters it once, 0 allowed
(`POST /orders/{id}/address-changes/{changeId}/surcharge`, `sales-address-change-fees:CREATE`; worklist
`GET /orders/address-changes/surcharges-pending`); the ADDRESS_CHANGE_FEE item opens at the entry. The row stays
append-only but for that one update, pending to entered with who and when, every other column as it was
(`tg_order_address_change_surcharge_entry`). The surcharge is invoiced on the next goods invoice drawn after its entry.
Neither fee is entered on a CANCELLED order (decision of 19/12/2026, V20270421009200): 409
`ORDER_FEE_ENTRY_ORDER_CANCELLED`, stated again in both entry triggers, and such rows leave both worklists.

**A delivery with exceptions gets a "Giao thiếu N thùng" card (P7b, V20270401000300-700; 17 §4.16, §5.8).**
`ShortfallCardListener` (after commit, on `ShipmentDeliveredWithExceptions` and `DeliveryOutcomeCorrected`) calls
`ShortfallCardService.redraw`: one card per shipment's shortfall (`delivery_shortfall_card` + lines; one live -
SENT / ANSWERED - per shipment), the threshold the contract's `quantity_tolerance_percent` of the shipment's cartons,
rounded down: at or under it ANSWERED with REDUCE (UNDER_THRESHOLD), above it SENT - waiting for Sales - until
`delivered_on + shortfall_choice_days`; a changed shortfall SUPERSEDES the live card, none left EXPIRES it. A contract
from before the rule (`shortfall_choice_days` NULL, GT-27) has no threshold and is never reduced by itself - Sales are
reminded (`ShortfallCardJob`, daily, which also pre-selects REDUCE on the overdue cards of the others - ANSWERED, choice
source EXPIRED; Sales still execute it). **GT-43 (owner 14/12/2026): only Sales choose, in the same step as they carry
it out, and the choice is final.** `POST /orders/{id}/shortfall-cards/{cardId}/execution` `{version, choice?,
targetBatchId?}` (`ShortfallCardService.execute`): on a SENT card `choice` is required - MAKE_UP_WITH_NEXT_BATCH (with
`targetBatchId`, the next unreleased batch the option names), MAKE_UP_SEPARATE or REDUCE - recorded as SALES (who, when,
a snapshot) and saved ANSWERED first (the DB never takes SENT → EXECUTED, and `check_order_reduction` wants the card
ANSWERED), then carried out; an ANSWERED card is carried out as chosen. The customer only reads the card (`/me` reads,
chat card `DELIVERY_SHORTFALL`, `AfterSalesCards.shortfall`); their `/choice` endpoint is gone (cards they chose before
keep choice source CUSTOMER). REDUCE writes `order_reduction` + lines (cartons at the line's price with VAT) and
publishes `OrderReduced` for payment (P8) - the order and batch lines are NOT decremented (batch lines are frozen after
sending; the shipment still carries the units). A reduction is never reversed: the TT-9 reversal, its endpoint and
`OrderReductionReversed` are gone, and `check_order_reduction` refuses a new reversal (V20270402000700; `reverted_*` are
read only for older rows). A correction that would give back reduced or made-up cartons is refused in its own
transaction (`SHORTFALL_REDUCTION_IN_PLACE`, `requireNoReductionUndone`, `OrderShipment.requireNothingSettled`).

**P7c: what a card carried out does to the order (V20270401000800 / 0900; 17 §4.6 step 20, BR-40).** The delivery
with exceptions records per line how its missing cartons were settled: `order_shipment_line.reduced_cartons` (a
reduction in force - owed to nobody, counted as received) and `made_up_cartons` (a make-up - the units leave the
shipment, owed again). `OrderShipment.openShortfall` / `pending` / `deliveredSettled` / `heldUnitsOf` /
`deliveredUnits` read them: the order is DELIVERED and a batch DELIVERED (`DeliveryBatchService.deliveredBatches`,
`stateOf`) only once every carton is received, reduced or delivered by its make-up shipment. Stated again in the
database: the columns equal what the cards say (`tg_order_shipment_line_settled`, `tg_order_reduction_settled`,
`tg_delivery_shortfall_card_settled`, deferred) and `tg_order_delivered_settled` (deferred) refuses DELIVERED
otherwise. Nothing gives a settled carton back (GT-43): no reversal, and a correction never undoes one
(`OrderShipment.requireNothingSettled`). A redrawn card counts only what is still open. **A make-up**
reuses the D58 redelivery machinery keyed by the card instead of a case: holds of its own
(`delivery_shortfall_card_hold`, `ShippingWarehouseService.holdMakeUps`, topped up first by `topUpWaiting`, carried
through allocation and reallocation), a release alone (`OrderReleases.ReleasePlan.MAKE_UP`, as soon as it is held,
never while a batch is on its way out) or in the same release as the batch it rides with
(`applyBatchRelease`; one not held yet never holds the batch back - it goes alone later), a second pick of the old
batch (`pick.make_up_card_id`, `PickJpaEntity.getRedeliveryKey`: fulfillment hands the order the case or card id in
the same places - `redeliveryToPick`, `redelivery`, `ShipmentHandover.redeliveryCaseId`), its own flight
(`OrderServiceImpl.makeUpFlight`: only its units are due; make-up units never make a batch a partial shipment), and at
the handover the card names the shipment (`make_up_shipment_id`). While a make-up is released and not handed over
nothing more of the order is released (`SHORTFALL_MAKE_UP_IN_FLIGHT`). A make-up shipment that fails opens a failure
case; one delivered with exceptions draws a new card.

**No hold at a failed delivery (owner 12/12/2026, BR-42, GT-9; V20270401001100).** A failed delivery, its return
receipt and a withdrawn redelivery never put the order ON_HOLD any more: the order follows its shipments
(SHIPPED, PARTIALLY_FULFILLED - DELIVERY_FAILED until P9, below) and the failure case alone holds later batches back
(`caseAwaitsSales`). An old DELIVERY_FAILED hold is lifted by the migration, or at its next shipment change. Where the
text below says "the order ON_HOLD (DELIVERY_FAILED)" or "held again", that is the rule before 12/12/2026.
**Owner decisions 12/12/2026 on make-ups and reductions.** "With the next batch" with no batch left unreleased is
carried out on its own (`make_up_switched_to_separate`). A make-up short of stock gets a MAKE_UP production order
(`production_order.shortfall_card_id`, `ShortfallMakeUpProductionListener` after the execution) while its warehouse has
one workshop in use; with several the coordinator is told (`ShortfallMakeUpAwaited`) and draws it up (`POST
/production-orders/make-ups`), one or more per card - its cartons are what is made once, not the card. A carton of the SKU
written off as damaged at the make-up's warehouse since it was carried out may be printed again, by the coordinator and
only while the make-up lacks it (`makeUpLacking`: less what is held, on its way, or received and not put away yet;
`check_production_order_make_up_cartons`). Once the make-up is released, a damaged carton is replaced from stock only.
A closure of the rest or a termination cancels a make-up not handed over (`make_up_cancelled_at`, holds released,
task withdrawn) and reduces its cartons (OrderReduced); one handed over refuses it (`SHORTFALL_MAKE_UP_ON_ITS_WAY`).
A reduction that delivers the order publishes OrderDelivered and the order is delivered in full as of it
(`order_shipment.shortfall_settled_at`). An overdue card is only pre-selected REDUCE; Sales execute it.

**P7c fixes to P7a.** A termination may come before the goods are back (17 §4.15 step 64): a shipment still
DELIVERY_FAILED (its receipt not confirmed) has its units owed again and closed with the rest
(`Order.releaseReturnsOnTheirWay`, V20270401001000), its later receipt only books the goods in. A LOST / DAMAGED case
the receipt closes lifts the DELIVERY_FAILED hold (`followFailureHoldAfterReceipt`). A redelivery split over two
vehicles (BR-56): the case names the first part; a further part leaves it as it is (`carriedOnAnotherVehicle`).
A GT redelivery released holds later batches until its result, not only its handover - BR-42 / §5.5: the batch's flag
stands until every case of it is closed (`DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT`). P8: a GT fee is invoiced once **by
decision** (below).

**P8: the money of deliveries with exceptions, reductions and failed deliveries (V20270402000100-900; 15 §4.1 step 2a,
§4.2 step 6c, §4.5, §4.6 steps 19a-19d, §5.2, §5.6, BR-34 ... BR-39).** *Split* (BR-38): once a batch's first delivery
is over with exceptions (`InstallmentOrders.batchReceipts`: its shipments - not a make-up one - all DELIVERED /
DELIVERED_WITH_EXCEPTIONS), `InstallmentService.deliveredWithExceptions` splits each AFTER_DELIVERY installment tied to
it: the ORIGINAL row keeps `floor(owed x received value / carried value)` (never below what was paid: paid above the
share, it keeps what was paid and the REMAINDER is only the unpaid) and is due from the delivery; the REMAINDER is a new
row (`split_role`, `parent_installment_id`, seq = 40 + the original's, no plan row, reference `DOT<n>CL`) due when the
batch is delivered in full (make-up delivered, or reduced; `follow`). The amount of an installment moves only within a
pair (`tg_installment_split`: original + remainder = the plan row); `follow` never redates an original nor one due by
`due_basis = HOLD_FOR_CUSTOMER` (TT-6: due from Sales' decision to keep the goods). A correction re-splits while the
remainder is not due (TT-20), makes it due at once when nothing is missing (TT-9), takes the original's milestone back
on a failure. *Reduction* (BR-37): `ShortfallCardService.reduce` calls `payment :: api` `OrderReductions.settle` in its
transaction - `ReductionPlan`: the reduced batches' remainders first (else their installments), then the unpaid ones from
the last; each cut an `installment_reduction` row with `reduction_id` (settlement_id NULL); the excess a
`customer_payable` (REDUCTION). Final (GT-43): there is no revert, and `ORDER_REDUCTION_MONEY_SETTLED` is gone (the
DB still lets a row reverted before stay so). *Payables* (`customer_payable`): one per settlement that makes
money refundable (`OrderSettlementService.save` → `CustomerPayableService.openForSettlement`; V20270402000300 backfilled
the old ones), a reduction's excess, a termination's closure re-labelled FAILURE_TERMINATION (`FailedDeliveryTerminated`
listener), what was paid on a GT fee cancelled with its decision (FEE_CANCELLED, GT-44). The customer's choice (Sales, or the portal; none = refund): CREDIT makes a `customer_credit` of what is
still to refund (TT-19); a change of mind turns its rest back into a refund. The order's figures: phải hoàn = payables in
force, đã hoàn = live refund records, đã chuyển thành khoản trừ = credits less what was turned back, còn phải hoàn the
rest (`payment.order_refund_remaining`, `assert_order_refund` holds refunds + credits to the payables).
`RefundProgress.refundable` is payable less credited, so `outstanding` is "còn phải hoàn". *Offset receipts*
(`payment_receipt.kind` OFFSET, `customer_credit_id`, no reference): one installment - or, since TT-22 (14/12/2026,
V20270402000900), one fee item (CANCELLATION_FEE, FAILED_TRIP_FEE, ADDRESS_CHANGE_FEE; a cancelled order's fee item too,
as a bank receipt) - of another order of the credit's customer, at most what is left of the credit and what the item
owes; a void restores the credit; not in the bank ledger nor in the finance overview's money in (TT-16, TT-17). A
receipt of an order that kept money as a credit, or that a reduction or a cancelled GT fee (GT-44) worked out on
afterwards, is not voided (TT-18). *GT redelivery fees*: due when the Accountant enters them (P7a, owner 18/12/2026) and invoiced
once each by decision (`einvoice_line.delivery_failure_decision_id`, `tg_einvoice_redelivery_fee_once`): on the shipment that
delivered again for it, else - its trip will not arrive (the system withdrew it, the case moved on, it came back) - on
the next goods invoice or the rest's (`DeliveredShipmentsService`); a fee cancelled with Sales' withdrawal never
(GT-44). D58 cases keep one fee per case. *P9*: no new REFUNDED / PARTIALLY_REFUNDED
(`DeliveryFailureService.LEGACY_REFUND_BRANCH` false); a carrier-ended order closes from RETURNED / PARTIALLY_FULFILLED
once nothing is left to refund (`Order.closeWithoutRefund`, `check_order_closed_without_refund`), and DELIVERED →
COMPLETED waits for it too (TT-14). The customer-return (RMA) path is unchanged: `ReturnRequestService.followReturns`
still moves a RETURNED order to REFUNDED / PARTIALLY_REFUNDED once its returns are RESOLVED and refunded (open question
against TT-8). *P9, no order status DELIVERY_FAILED* (17 §5.1, GT-9, GT-34; V20270402001000): a failed delivery -
recorded by the driver, on their behalf, or by a correction - leaves the order where its shipments put it
(`Order.shipmentsStatus`): SHIPPED, or PARTIALLY_FULFILLED if it was; a DELIVERED order corrected to a failure goes back
to SHIPPED; a termination with nothing delivered goes RETURNED (SHIPPED → RETURNED, D58 point D); a claim ending without
money goes back to SHIPPED (BE-46). No edge leads into DELIVERY_FAILED (enum and `order_status_transition`); its edges out
stay. The migration moved the orders still DELIVERY_FAILED to SHIPPED (PARTIALLY_FULFILLED when they owe units), its
reason cleared. The whole-order path (no shipments, historical) keeps the order SHIPPED on a failure
(`Order.markDeliveryFailed` writes nothing) and SHIPPED → RETURNED on its goods back. The customer's `deliveryState`
reads a SHIPPED order with nothing on its way and a shipment failed or back as DELIVERY_FAILED. Where the text below says
"the order stays DELIVERY_FAILED", read SHIPPED / PARTIALLY_FULFILLED.

A shipment the carrier brings back moves the order's status at once, but **its units and its money move only when the
warehouse confirms the return receipt** - the carrier's report is a word, the receipt is the goods seen (L-I8). At the
receipt the shipment's failure reason chooses one of two paths (redelivery spec r2,
`DeliveryFailureReason.waitsForSalesDecision`), and is locked from then on (G2: `OrderShipment.correctFailureReason`,
`tg_order_shipment_reason_locked`).

```
carrier reports it back (needs fulfillment-delivery-outcomes:APPROVE) → shipment RETURNED. Nothing closed, nothing
    settled. LOST / DAMAGED: order RETURNED (nothing delivered) or PARTIALLY_FULFILLED. Any other reason, or none
    (17 §4.15 step 62): the order stays SHIPPED (P9; DELIVERY_FAILED before), a delivery_failure_case opens OPEN with no receipt
    (OrderServiceImpl.recordShipmentReturned → DeliveryFailureCase.openAtReport; Sales are told), and no later batch
    is released (G1, DELIVERY_FAILURE_DECISION_PENDING). Sales may already terminate (below).
return receipt confirmed → ReturnedGoodsReceived → ReturnRequestService.goodsReceived (no return request named)
    → DeliveryFailureService.goodsReceived:
      LOST / DAMAGED (the carrier's): Order.closeReturnedShipment closes the shipment's units
      (order_shipment.units_closed_at + closed_goods_value), PaymentService.settleShipmentReturn settles them in the
      same transaction (own batch first, then older debt, the rest refundable; kind SHIPMENT_RETURNED),
      ShipmentReturnSettled after commit; a delivery_failure_case records the cartons (units counted, not labels)
      and is CANCELLED at once (closure RECORDED_ON_RETURN).
      any other reason, or none (R1): the receipt is attached to the report's case (receipt_id, goods_back_at - the
      day the customer's answer period counts from, step 66); Order.awaitDecisionOnReturn - units_closed_at and
      path_fixed_at set, closed_goods_value NULL: the units are OWED AGAIN on the order, nothing closed, nothing
      settled; the order ON_HOLD (DELIVERY_FAILED) from PARTIALLY_FULFILLED; the case stays OPEN for Sales (R3
      reminders, the contract's failed_delivery_reply_days or the configured default).
      the rest already closed (a termination before the receipt, or any closure of the rest): nothing waits - the
      receipt only books the goods in; no hold, no second case, no second fee (Order.canAwaitDecision).
      Once per shipment: a later receipt of it adds cartons, closes nothing.
Sales terminate (POST /orders/{id}/delivery-failures/{caseId}/cancellation): cause required (decided_cause; another
    OPEN case of the order needs its own in otherCauses), basis required (termination_basis AGREED / NOTICE - recorded
    only, it changes no fee limit). Goods still on their way are taken in (Order.releaseReturnsOnTheirWay), the hold
    lifted, the whole undelivered rest closed with the agreed fee (REMAINDER_CLOSED) - labelled cartons of later
    batches too: fulfillment cancels them as a cancelled order's (OrderRemainderClosedListener, reason
    DELIVERY_FAILED).
Sales deliver again (POST .../{caseId}/redelivery, PR 2; gone, legacy rows only - a GT case's fee is the Accountant's,
    P7a): mode OWN_TRIP | WITH_NEXT_BATCH, cause, redeliveryFee (before VAT, required, 0 allowed), only once the goods are received (DELIVERY_FAILURE_GOODS_NOT_RECEIVED before) →
    case REDELIVERY; once no other case waits the DELIVERY_FAILED hold is lifted and the holds it suspended come
    back one by one (resumeAfterDeliveryFailure); nothing charged yet. Before its release Sales may withdraw it
    (POST .../redelivery-withdrawal: back to OPEN, the order held again); terminating withdraws it at any time before
    its handover, picked or not - only tasks whose goods have not left are cancelled; a batch delivered or handed
    over keeps its task, and a carton that left in a shipment is never put back (PickListService, round 2 N1).
    release (warehouse manager; GET .../release-warnings says what it will release): every path first refuses while
    goods delivered again are released and not handed over (DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT) or a return awaits
    Sales (G1, DELIVERY_FAILURE_DECISION_PENDING). OWN_TRIP releases the returned cartons alone, never while a batch is
    on its way out (DELIVERY_FAILURE_BATCH_IN_FLIGHT); WITH_NEXT_BATCH (offered only while that batch may be released
    now and ships from the warehouse holding the goods) releases every case riding with it and the batch in one step,
    and the returned goods leave in the batch's load plan, on a vehicle carrying the batch - the batch itself may use
    several (DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER at plan confirmation and departure; ridesWithShipmentIds on the
    plan and load views); once the batch's plan has finished without them (its last vehicle left, dropped, called
    off or cancelled), their decision is withdrawn (missed ride: OPEN again, reason MISSED_RIDE, nothing charged, the
    customer's answer period restarted, Sales told in their inbox after the commit, the order not put on hold - the
    next release waits for the case instead)
    → a second pick (pick.redelivery_case_id; the create-task list offers the order while a released case has no
    pick - an OWN_TRIP release writes no delivery_batch_release row, TaskCandidateService), carton check, vehicle →
    handover: case REDELIVERED, fee PENDING →
    re-evaluated from the trip's facts (TripFee) at every change: delivered → CHARGED (FAILED_TRIP_FEE item, fee + VAT);
    LOST/DAMAGED, a follow-up case closed with a cause not the customer's or by the system, or the order closed while
    pending → DROPPED; the follow-up case closed for good with the customer's cause → CHARGED; a delivery corrected to
    a failure and back moves it again (an item undone is cancelled, what was paid owed back). The
    e-invoice line carries the rate of the invoice day, flagged against the case's.
lost parcel (DELIVERY_FAILED, reason LOST) → Sales: POST /orders/{id}/shipments/{shipmentId}/lost-closure with the
    carrier's confirmation (sales-lost-shipment-closures:APPROVE) → closed and settled the same way, at that moment.
refunds recorded → REFUNDED / PARTIALLY_REFUNDED (DeliveryFailureService.followRefunds; nightly too) → CLOSED.
    (P9: no longer - the order stays RETURNED / PARTIALLY_FULFILLED and closes once nothing is left to refund.)
```

- **Owed again** (`OrderShipment.owedAgain`: units_closed_at set, closed_goods_value NULL) is the one marker of units
  Sales still decide - a waiting return, or a row backfilled by V20261217000400. units_closed_at alone no longer means
  "settled": `DeliveryBatchService.deliveredBatches` does not count such a shipment (no early AFTER_DELIVERY, G6),
  `check_order_closed_without_refund` refuses to close an order that still owes a unit (G4), and every "nothing more
  is coming" rule (`deliveriesOver`, `endedByCarrier`, `deliveredInFullAt`) stays false because the units are
  outstanding again. A report or a query that sums closed goods must filter `closed_goods_value IS NOT NULL`.
- `path_fixed_at` / `owed_again_ended_at` tell the rows this path writes from the old ones: a row backfilled by
  V20261217000400 has neither and keeps every rule it had (D58 (9): its batch delivery facts, AFTER_DELIVERY dates,
  reason edits, and its termination's money - A1 is not applied to it). `OrderShipment.awaitsDecision` = owed again
  on this path and not yet ended by a termination or a redelivery; `DeliveryBatchService`, `Order.owesUnitsOf` and the
  SQL work queue (`DeliveryFailureCasesAdapter.AWAITING_DECISION`) read that, not `owedAgain` alone.
- Holds under a failed delivery (17 §4.9, BR-17; review lifecycle M2): while the order is held for DELIVERY_FAILED
  every other hold is **suspended**, never resolved - its `order_hold` row stays open with `suspended_at` set
  (`uk_order_active_hold` counts only the hold the order stands on), also for one that arises meanwhile
  (`OrderServiceImpl.putOnHold`, `installmentsShort`, a short pick). A redelivery (PR 2,
  `resumeAfterDeliveryFailure`) holds the order again for the newest of them, and resolving that one restores the next
  (`restoreSuspended`); a termination resolves them all with it, by the Sales user who decided (`resolveHoldRow`). The warehouse receiver never resolves a hold.
- The cause Sales found (`delivery_failure_case.decided_cause`, written once, never on an OPEN case) is not the
  shipment's `failure_reason`, which only chose the path. It no longer decides any shipping fee: open decision A1
  (`waivesShippingFeeOnTermination`) went with the Q-19 waiver (below).
- Goods held for an OPEN case are only what came back into stock (`DeliveryFailureCase.unitsWanted`: restocked
  cartons, nothing on its way, nothing NOT_STOCKED), in whole cartons rounded down (`wholeCartonsToHold` never throws:
  one bad case must not stop every top-up).

- Shipping fee (owner decision 18/12/2026, "bỏ hẳn phí vận chuyển"; V20270421006000): **no shipping fee is ever
  waived** - the WF-05 Q-19 waiver, its "whole return" edge and A1 are gone for every order. There is no shipping fee
  line on a new order (the unit cost carries freight; a line has no per-carton surcharge, `SupplementRules` no longer
  asks for one); an order signed before keeps its SHIPPING_FEE line as history, invoiced whole, shared by goods value
  over its deliveries (`FeeAllocation.shippingShareByValue`) and its rest by the fee-rest invoice
  (`drawUpShippingFeeRest`, `FeeAllocation.shippingRest`). A closure settles goods only (`order_shipment.closed_goods_value`,
  `order_settlement` without `shipping_fee_waived_amount` / `returned_goods_amount`); a rest invoice takes no portal
  reduction. `Order.deliveredSomething` is the one "nothing delivered": Q-6 liquidation and PARTIALLY_RETURNED read it.
  The quote's shipping estimate went too (`ordering.quote_shipping_estimate` dropped, V20270421006010).
- After delivery money: an order counts as delivered in full from its facts (`Order.deliveredInFullAt`, X-3): nothing
  still coming and something delivered; the date is the latest of the last delivery and the closures (Q-3). Never
  the date of whichever delivery happened to be recorded last (BE-04).
- The contract ends COMPLETED only if a shipment was DELIVERED, else LIQUIDATED (Q-6); an order cancelled after
  signing liquidates its contract once its money is settled (nightly step LIQUIDATE_CANCELLED). The database checks it
  (`check_sales_contract_transition`).
- A completion hold keeps the order from COMPLETED, CLOSED and PARTIALLY_FULFILLED → PARTIALLY_REFUNDED (Q-17,
  `tg_order_completion_hold_respected`). From the refund branch an order closes only once every delivered shipment's
  return window ended (Q-16 = b). `GET /orders/{id}` shows all of it (`settlementReadiness`, from
  `SettlementReadiness`, the source the nightly run decides by).
- Orders held for `DELIVERY_FAILED` before RTM-RETURNED take the same exit as a waiting return: a receipt of a
  shipment whose units they still owe opens an OPEN case (BE-16), and Sales decide it like any other.
- **Redelivery (PR 2; D58 (3)-(4)).** A redelivery is a new shipment of the same order and batch; the returned one stays
  owed again. The fee rules of this bullet are the `legacy` rows' only: on a GT case the Accountant enters the fee after
  Sales' decision, VAT at the STANDARD rate of the entry day, due from that entry (P7a). The D58 fee: above 0 only for a
  decided cause of the customer's (G10) and a contract printing the clause (A6, `DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT`); VAT = `CarriageTax` at the STANDARD rate of the decision day, fixed on
  the case (`DeliveryFailureCase.Redelivery`, columns written once). `FAILED_TRIP_FEE` is revived as the redelivery fee
  item, in one explicit lifecycle per case (round 3): `redelivery_fee_state` PENDING / CHARGED / DROPPED from the
  handover on, set only by `OrderServiceImpl.reevaluateTripFees` from `TripFee.decide` - the trip's status and reason,
  the follow-up case's status and recorded cause, whether the order can still wait - after every event that changes
  them; a decision or a withdrawal never settles a fee. CHARGED opens an item through `payment :: api RedeliveryFees`;
  leaving CHARGED cancels it (`RedeliveryFees.cancel`, paid in part or in full) and adds what was paid to
  `redelivery_fee_refund_owed`; charging again opens a NEW item, due from that outcome - a cancelled item never comes
  back and its money is never credited (round 5, owner: no netting); it stays owed back until Accounting record the
  refund. Not part of the order's refund: Accounting refund it by hand from
  `GET /api/v1/orders/delivery-failures/refunds-owed` and record it - the whole figure, dated no earlier than the trip -
  with `POST .../{caseId}/redelivery-fee-refunds` (`payment-refunds:READ/CREATE`, `delivery_failure_fee_refund`,
  append-only); the case then leaves the list. A refund recorded by mistake is voided with why
  (`POST .../redelivery-fee-refunds/{refundId}/void`, `payment-refunds:UPDATE`, `delivery_failure_fee_refund_void`) and
  owed again. The database lets the figure fall only with a refund row, and rise back only with a void row, of the same
  transaction (`check_delivery_failure_case`), so both rows are written before the case. The flight a
  shipment leaves on is `OrderServiceImpl.flight`:
  an own trip alone (never released while a batch is on its way out, `DeliveryBatchService.onItsWayOut`), else the
  latest batch with every case riding with it (`BatchInFlight.together`: the riders leave in the batch's plan on a
  vehicle carrying it, `RidingTogether.requireRidersWithTheirBatch` at plan confirmation and departure, never alone; a
  plan carrying the batch finished without them withdraws them - `PlanVehicles.completeIfDispatched`, the one place a
  plan turns DISPATCHED, asks `MissedRides` → `OrderService.withdrawMissedRides`, never during one vehicle's
  departure; audited per case withdrawn, `MissedRideWithdrawal`); units owed again by returns
  not on the flight are not due
  on it (`Order.unitsOwedAgainExcept`), so an undecided return never makes a batch a partial shipment. WITH_NEXT_BATCH
  is offered only while `DeliveryBatchService.rideableAfter` names the batch (releasable now, same warehouse); several
  cases may ride with it and are released with it in one step (check_delivery_failure_case: the batch's release row at
  the same moment). A batch counts a redelivered shipment's units only through the redelivery shipment once it is
  DELIVERED (`deliveredBatches`, review M3). Only the partner's release is an `OrderReleased`; `Installment.reach` never makes a
  BEFORE_DELIVERY due twice. The fee is invoiced once **by case** (`FeeAllocation.redeliveriesToCarry`,
  `tg_einvoice_redelivery_fee_once`), on the redelivery shipment's original - or, when that trip never arrived
  (came back again, or lost: the fee item stays owed), on the order's next goods invoice drawn after it, like an
  address-change surcharge (`DeliveredShipmentsService.redeliveryFees`), and only when no delivery follows on the
  fee-rest invoice (`OrderShippingFee.redeliveryFees`; owner 2026-12-01). A returned shipment whose units left on a
  redelivery ends its PR 1 wait at that handover (`Order.redeliveredUnitsOf`, `order_shipment.redelivered_at`) and is
  not "ended undelivered": a redelivered order is DELIVERED. A redelivery waits for the
  return receipt (`DELIVERY_FAILURE_GOODS_NOT_RECEIVED`; `ck_delivery_failure_case_receipt` allows no REDELIVERY
  without one), while termination may come from the report - AGREED at any time, NOTICE only once the goods are back
  and the answer period passed (`noticeAllowed`; 400 field basis), counted from the receipt or, after a missed ride
  (the warehouse's failure), from the latest one (`DeliveryFailureCase.replyPeriodFrom`, `last_missed_ride_at`; a
  withdrawal by Sales neither restarts it nor undoes an earlier restart; Sales' overdue reminder comes again for each
  restarted period). Past a contract's 20 fee item numbers a charge answers 409 `CONTRACT_FEE_ITEMS_EXHAUSTED`. The closure of the rest is refused while a return
  waits for Sales or a case is OPEN or REDELIVERY (`ORDER_DELIVERY_FAILURE_USE_DECISION`): terminate the case. A
  termination weighs A1 per case, a REDELIVERY case by the cause recorded at its decision. An OPEN case holds only its
  own cartons out of quarantine and put away (`CartonReturns.putAwayOf`, review S3). Rows decided before PR 2 keep the
  old `ck_delivery_failure_case_fee` branch, are never invoiced, and do not block a release (review m1).
- **No fee suggestion** (decision 2026-12-02, Q14): delivering again is booking another vehicle; the Accountant
  enters the redelivery fee (owner 18/12/2026, P7a), as the contract allows (`V20270206000130` dropped the rental-price suggestion).

Lock order: order row → (installments) → SKU advisory locks. A case is written only under its order's lock.

An installment has no OVERDUE status any more (WF-05 fix plan, section 8): overdue is `Installment.overdue(today)` /
`payment.installment_is_overdue`, worked out from the due day; there is no nightly overdue job.

### Print methods and the design review (ADR-0020)

The print configuration is `product`'s: methods (`product.print_methods`), the matrix of print product type x layout
(`print_method_rules`), variant exceptions (`print_variant_rules`), manual type assignments, and the history
(`print_rule_changes`, one change set per save). `PrintRuleResolver` is the one place the tiers merge, per template
(`PrintMethods.optionsOf(templateId)`); `product.effective_print_rule` repeats it in SQL and
`PrintRuleSqlParityIntegrationTest` keeps the two equal - change both or neither. The band check (a frame must fit the
template's own band) is Java only, reported as `BAND` in `/print-methods/effective`. A method save locks the method row
and checks the version read; `POST /print-methods/{id}/impact` runs the same edit on a copy and writes nothing. Other
modules' counts come through `product :: spi` and are null, never 0, while nobody answers.

A design carries its method and layout (`design_draft.print_method_code`, `print_layout`) and, once submitted, the
colours the server counted over the whole design and its review flags (`counted_colours`, `review_flags`, one
`LayoutPreflight` finding each, graded BLOCK / REVIEW / NOTE). A batch submission (`DesignBatchSubmissionService`) reads
images and runs the preflight with no transaction held (`DesignImageAnalysisService` downloads with no connection
pinned), then one short transaction locks the project, then each design in id order. A submitted design waits in
`SALES_REVIEW`, then `PENDING_REVIEW` for the coordinator; staff never change the method - a return may suggest one
(`design_decision.suggested_print_method_code`). A rendered file stores the rule's fingerprint
(`design_artifact.print_rule_fingerprint`), never a rules version. The approved snapshot freezes method, layout,
confirmed colours and plates and the rule (`design_snapshot.print_rule`); every reader takes the facts from there
(`design :: api DesignPrints`, `SkuDesign.print`) and shows them descriptive only - no price reads them. A workshop
prints only the methods it declares (`/workshops`, `Workshop`; none declared prints nothing), each with a minimum
quantity and lead time that are shown and refuse nothing. A plate set is kept by a workshop.

---

## 5. Known traps — do not reintroduce these

Review rounds during construction found and fixed a long list of defects, all of which compiled
cleanly and most of which passed a single-request happy-path test. That history is not recorded in
the repo, so take the list below as guidance rather than as an audit trail — but every item in it is
verifiable against the code and most are pinned by `BaseLayerRegressionTest`. The pattern matters
more than the list: in this stack, the dangerous failures are silent.

**Spring proxying — the annotation is ignored, nothing warns**
- A non-public `@Scheduled` / `@ApplicationModuleListener` method is not advised. `verify.py` and
  `ArchitectureTest.proxiedMethodsArePublic` check this.
- A controller handler that is not public may not get `@RequiresPermission` applied — an endpoint
  with no authorisation at all.
- Self-invocation bypasses the proxy entirely.
- Package-private `@Transactional` works only under CGLIB. `IdempotencyTransactions` and
  `AuditWriter` are package-private *classes* with *public* methods for exactly this reason.

**Caching**
- `CacheConfig` calls `transactionAware()`, so every cache is wrapped in
  `TransactionAwareCacheDecorator` — which defers `put`, `evict` *and* `clear` to after commit.
  Inside an after-commit callback you must use `evictIfPresent` / `invalidate`, the two methods that
  pass through; `evict` would register a second synchronization the commit loop never runs, and the
  eviction would vanish while the log claimed success.
- `new GenericJackson2JsonRedisSerializer(mapper)` does **not** enable default typing. Without it,
  the second call to any `@Cacheable` method throws `ClassCastException: LinkedHashMap`. The cache
  uses a mapper copy with a restricted `PolymorphicTypeValidator`.
- `CacheConfig` keeps `proxyBeanMethods` ON. With it off, `CachingConfigurer` produces two
  `CacheManager` instances.

**Security / data scope**
- `Specs.eq` returns `all()` for a null value — right for an optional filter, catastrophic for a
  scope. `OWN` scope with a null user id now throws instead of matching every row.
- `@RequiresPermission` is `METHOD`-only. On a TYPE it compiles, passes startup validation and
  enforces nothing, because the pointcut is `@annotation`, not `@within`.
- The guard saves and restores the scope rather than clearing it, so a nested guarded call does not
  wipe its caller's scope.
- `stockflow.security.enabled=false` conditions the guard away, which means no scope is ever set and
  every scoped query would 403. `UnsecuredDataScopeFilter` supplies a system scope in that profile;
  `PermissiveSecurityConfig` does the same job one layer up at the filter chain. Turning security
  "off" without both makes the application *stricter*, not looser.
- `CurrentUserProvider.current()` must never throw. `RequestLoggingFilter` calls it from a
  `finally` block, where an exception replaces the response the application was about to send and
  escapes `@RestControllerAdvice` entirely; `AuditAspect` calls it around a business operation it
  must not fail. A JWT whose `sub` is not a UUID, or whose `scope_level` is unrecognised, is an
  ordinary token shape, not a reason to break the response.
- **Permissions and scope are not in the token** (ADR-0008). They are resolved per request from
  Redis (`RoleAuthorizationCache`, keyed by role + `app_role.version`) and carried on
  `StockflowAuthenticationToken`. Never read a `permissions` or `scope_level` claim — a token issued
  before the change still has them, and they are stale by design.
- **Any write to `identity.role_permission` must advance `app_role.version` in the same
  transaction** — the service does it with `advanceVersion`; a migration that changes seeded grants
  must `UPDATE identity.app_role SET version = version + 1` for those roles, or holders keep the old
  grants for up to an hour. Never `DEL` authorisation keys to "invalidate": moving the version is the
  invalidation, and a delete reopens the race the version exists to close.

**Persistence**
- `BaseEntity.equals`/`hashCode` are final, so they read through `getId()`, never the `id` field —
  on an uninitialised proxy the inherited field is null and an entity would not equal its own proxy.
- `BaseEntity` implements `Persistable`. With an application-assigned id and a primitive
  `@Version`, Spring Data's `isNew()` answers false for everything and `save()` always merges: a
  SELECT before every INSERT, and a returned instance that is not the one passed in.
- Hikari needs `auto-commit: false` alongside `provider_disables_autocommit: true`, or
  `@Transactional` rollback becomes a no-op.
- **A list's default order is the row changed last first** (owner decision SORT-COL-0303):
  `coalesce(last_modified_at, created_at) DESC, id DESC`, as `SortWhitelist.withDefaultUpdated()` for a list with a `sort`
  parameter or `SortWhitelist.updatedFirst()` for one that builds its own `Pageable` - never a hand-written
  `createdAt DESC`. `last_modified_at` is nullable, and PostgreSQL sorts NULL as the largest value, so a bare column puts a
  never-modified row first. Only a route, a timeline, a ledger, a catalogue with its own order or a report keeps another
  default. Auditing stamps `last_modified_at` only when a column of the row itself changed: news that lives in another table
  (a payment, a shipment, a return) must touch the row - `OrderActivityListener` does it for orders.
- Every entity carries the read-only `modifiedOrCreatedAt` formula (the sort key above). JPQL and Criteria queries need
  nothing, but a **native** query that returns an entity must select `AuditableEntity.UPDATED_COLUMN` beside its own
  columns, or Hibernate fails with "column modifiedOrCreatedAt was not found" on that path only.
  `ArchitectureTest.aNativeQueryThatReturnsAnEntityMustSelectTheSortKey` fails a repository interface that forgets it.

**HTTP**
- The idempotency filter stores only settled outcomes. `isStorable` excludes 408, 409, 423, 425,
  429 and every 5xx, which release the claim instead — caching a "try again" response makes the
  retry it asks for impossible for the full 24-hour window.
- Nor does it store a body that is neither empty nor JSON (`isReplayableBody`): a PDF holds NUL bytes the `text`
  column refuses, which turned a delivered file into a logged 500. Its claim is released; a retry prints again.
- An `IN_PROGRESS` claim has a 5-minute lease (`CLAIM_TIMEOUT`), because the cleanup runs in a
  `finally` that a killed JVM never reaches.
- `GlobalExceptionHandler` lists framework exception types explicitly. Anything missing is swallowed
  by the `Exception.class` catch-all and turns a 400/404/503 into a 500 with an ERROR stack trace.
  Server-fault messages are never returned to the client — they carry filesystem paths and upstream
  service names.
- `CorrelationIdFilter` is at `HIGHEST_PRECEDENCE`, outside Spring Security's `-100`, or 401/403
  bodies carry no correlation id.

---

## 6. Where to look

| | |
|---|---|
| `README.md` | stack, running it, module map, what `common` provides, the two rules |
| `docs/adding-a-module.md` | the checklist for a new module: shape, naming, step by step |
| `docs/adr/0005-modular-monolith.md` | why this is not microservices; ADRs 0001–0003 are what it replaced |
| `docs/adr/0010-rescope-b2b-printed-goods.md` | the 2026-11 rescope: what was removed, what replaced it, why the in-transaction design still holds |
| `docs/adr/0023-the-warehouse-prints-no-producer.md` | one warehouse prints and ships an order; what the producer was replaced by |
| `docs/adr/0011-stock-is-cartons-not-units.md` | inventory records cartons, not units: the target schema, the steps, which are done |
| kltn-docs repository (`docs/`) | **the business analysis, source of truth**: flows, state machines, business rules, open questions. The `business-docs` skill maps its sections to modules and says where a new decision goes |
| `docs/superpowers/plans/2026-11-07-rescope/` | the rescope plans and team plan (Vietnamese), package ids (4A-2, 4C-4, …) used in comments |
| `docs/business-design/` | pre-rescope analysis, kept for history and marked superseded; `db-design/schema.dbml` is current, generated from the migrated database by `tools/db/gen_dbml.py` |
| `tools/db/` | `orphan_check.sql`, the adversarial schema checks `qa/run.sh`, the DBML generator |
| `inventory/**` | the worked example. Every layer is implemented. |
| `tools/verify.py` | the fast static pass; its module docstring lists its checks |
| `.claude/skills/java-design-principles/` | SOLID/DRY/KISS/reuse-first, with a live example in the tree for each — the judgment the fitness functions cannot check |
| `.claude/skills/jpa-orm-review/` | N+1, lazy loading, fetch strategy, pagination, locking, transaction boundaries, and how to MEASURE query counts |

## 7. House rules for changes

- Run `ModularityTest` after any change to packages, `allowedDependencies` or `@NamedInterface`.
  Nothing else in the build notices when a named-interface reference is wrong.
- Never return a JPA entity from a controller, and never put one in `api`.
- State every invariant twice: once in the aggregate, once as a `CHECK` constraint.
- `EnumType.STRING` always. An ordinal enum breaks the day someone reorders the constants.
- Primary keys are `Identifiers.newId()` (UUIDv7). A random UUID scatters inserts across the index.
- If a fitness function is genuinely wrong, change it and write down why — in the class javadoc or a
  new ADR. Deleting a rule to make a build pass is the one thing that is not allowed.
- **Migrations are written by whoever builds the feature.** Tú is the schema owner and reviews them; since 2026-11-13
  Phương also changes the schema without his review.
  Add them to `db/migration` with the feature's code, versioned above the baseline (`ddl-auto: validate` means an entity change and its
  migration go in the same PR). Only add: never edit or delete a migration that has merged (Flyway validates
  checksums, and `develop` deploys), and never edit a demo migration — write a new one (the baseline and the demo seed included: they are
  applied wherever a database was rebuilt after 2026-11-11). Version
  `VyyyyMMddNNNNNN__<schema>_<what>.sql`, **newer than every migration on every branch already merged**, because
  Flyway does not run out of order; a branch carrying older numbers renames before merging, and `verify.py` catches
  duplicates. Removing a feature: clean the leftover rows in the migration (cancel or delete), then drop; no archive and
  no "refuse while rows are in progress" (the VPS database is rebuilt on deploy, owner decision QD-1); keep historical
  enum constants; rewrite SQL functions that mention dropped objects in the same file (Postgres does not track
  dependencies in function bodies); a write to `identity.role_permission` advances `app_role.version` in the same
  file. Every drop or CHECK change gets adversarial SQL under `tools/db/qa/` (run by `RepositorySqlQaTest`), and a
  lean `*MigrationUpgradeTest` when it changes rows that exist.
  Read `docs/business-design/db-design/README.md` before writing an entity (its "no one writes migrations" line is
  from September and no longer true).
- Cross-module references are foreign keys (ADR-0007). Validate a reference in the service first
  (404/409 with a real error code); tests use `support/DemoData` or `support/ReferenceRows`, never an
  invented id for another module's row.
- **Code on a branch made from the latest `develop`, never on `develop` or `main`.** Before the first edit:
  `git fetch origin develop && git switch -c <type>/<short-slug> origin/develop`, `<type>` one of `feat`, `fix`,
  `refactor`, `chore`, `docs`, `test` (a Jira key in the slug when there is one: `feat/scrum-839-…`). It reaches
  `develop` only through a PR. `.claude/hooks/require-feature-branch.sh` (PreToolUse) refuses edits inside the repo
  and `git commit` / `git push` while the checkout is on `develop` or `main`; do not get around it, switch branch.
- **Never `git commit` or `git push` without asking the repository owner first.** Editing the working
  tree is fine; putting changes into history or onto the remote requires an explicit go-ahead. This
  applies to any automated assistant working in this repo.
