# StockFlowCommerce — modular monolith

A finished-goods warehouse and B2B sales for a business whose cups and packaging are printed to its
wholesale customers' designs. The warehouse an order ships from also prints what it lacks, in its own workshops
([ADR-0023](docs/adr/0023-the-warehouse-prints-no-producer.md)); goods are received and kept in cartons.
Capstone **FA26SE029** · group **GFA26SE03** · supervisor **Nguyễn Minh Sang**.

One Spring Boot application, one Postgres database, **fourteen modules whose boundaries the build
enforces**. It is not a monolith with hopeful package names — a boundary violation fails
`ModularityTest`, in the pull request.

The previous architecture was fourteen microservices. Why it changed, what that bought and what it
cost, is [ADR-0005](docs/adr/0005-modular-monolith.md) — read that first if you only read one file.
The November 2026 change of scope (B2B only, printed goods, whole cartons, full truckloads) is
[ADR-0010](docs/adr/0010-rescope-b2b-printed-goods.md); the current business analysis is the kltn-docs repository.

---

## Stack

| | |
|---|---|
| Java | 21 (records, sealed interfaces, pattern matching, virtual threads) |
| Spring Boot | 3.5.0 |
| Spring Modulith | 1.4.1 — module verification, event publication registry, docs generation |
| Database | PostgreSQL 16, one database, one schema per module |
| Migrations | Flyway, timestamped versions |
| Auth | Spring Security OAuth2 resource server (JWT) + action-per-resource permissions |
| Tests | JUnit 5, AssertJ, ArchUnit, Testcontainers, `spring-modulith-starter-test` |
| Build | Maven |

---

## Running it

```bash
cp .env.example .env                 # every variable the app reads, documented
docker compose up -d                 # Postgres, Redis, MinIO, Jaeger, Mailpit
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

Or run everything in containers, which is also what proves the Dockerfile still works:

```bash
docker compose --profile app up -d --build
```

| | |
|---|---|
| API docs | http://localhost:8080/swagger-ui.html |
| Module structure (live, from the running app) | http://localhost:8080/actuator/applicationmodules |
| Traces | http://localhost:16686 |
| Captured email | http://localhost:8025 |
| Health, incl. object storage | http://localhost:8080/actuator/health |
| Which build is running | http://localhost:8080/actuator/info |

Swagger UI has an **Authorize** button — paste an access token and every protected endpoint is
callable from the browser.

The `local` profile adds `db/demo`, which seeds stock so the endpoints return something:

```bash
curl "localhost:8080/api/v1/inventory/stock-items/atp?sku=<a sku from db/demo>"
```

---

## The module map

```
com.stockflow
├── StockFlowApplication.java     @Modulithic(sharedModules = {"common", "contracts"})
│
├── common/          OPEN · value objects, errors, security, auditing, web plumbing
├── contracts/       OPEN · cross-module event records — flat, importing nothing
│
│                 every module below has the same two halves: api/ (public, named interface)
│                 and internal/ (private: controller, service, repository, entity, domain)
│
├── identity/        Users, roles, permissions, sessions              → schema identity
├── customer/        Profiles, addresses, segments                    → schema customer
├── product/         Product master, customer SKUs, print configuration → schema product
├── catalog/         Storefront catalog and search (no prices)        → schema catalog
├── inventory/       Whole-carton stock, ATP, holds, counts, quarantine → schema inventory
├── warehouse/       Warehouses, zones, bins, capacity                → schema warehouse
├── order/           Quotes, contracts, orders, production orders, returns → schema ordering
├── payment/         Contract installments, receipts, settlements, refunds → schema payment
├── invoicing/       VAT e-invoices per delivery, provider port, sandbox   → schema invoicing
├── fulfillment/     Picking, staging, carton check, load plans, carriers → schema fulfillment
├── procurement/     Goods receipts (production orders, returns)      → schema procurement
├── design/          Design studio, templates, snapshots, print jobs  → schema design
├── chat/            Conversations, messages, agent assignment        → schema chat
├── notification/    Templates, preferences, delivery log             → schema notification
├── reporting/       Read models and dashboards                       → schema reporting
└── assistant/       Read-only AI assistant, 15 tools (ADR-0014..16)  → schema assistant
```

### The layers, and where they live

The usual layers are all here — they sit **inside each module** rather than at the root:

```
com.stockflow.inventory/               <- the module: one business capability
├── package-info.java                     @ApplicationModule(allowedDependencies = {"warehouse :: api"})
│
├── api/                               <- everything other modules may import, and nothing else
│   ├── package-info.java                 @NamedInterface("api")
│   ├── InventoryService.java             the interface. 4 methods.
│   ├── ReserveStockCommand.java          the types in those method signatures
│   ├── ReserveStockResult.java
│   ├── StockAvailability.java
│   └── StockReservation.java
│
└── internal/                          <- invisible to other modules
    ├── controller/   InventoryController, request/response DTOs      (the controller layer)
    ├── service/      InventoryServiceImpl, listeners, schedulers     (the service layer)
    ├── repository/   StockPackageJpaRepository, adapters, mappers     (the repository layer)
    ├── entity/       StockPackageJpaEntity, ReservationJpaEntity      (the entity layer)
    └── domain/       StockPackage, Quantity, StockAllocator           (plain Java. No Spring, no JPA.)
```

`api` and `internal` are the two halves of every module. `api` is a **named interface**: Spring
Modulith exposes a module's base package by default and treats nested packages as internal, so
`api` needs `@NamedInterface("api")` to be public at all — and that is why a dependency on this
module is spelled `"inventory :: api"` rather than `"inventory"`.

What goes in `api` is decided mechanically, not by taste: **the service interface, plus exactly the
types that appear in its method signatures, plus what those drag in.** For `inventory` that is five
files and no others. `StockPackage` is the module's most important class and it is *not* there,
because it appears in no signature.

If you are used to `controller/` `service/` `repository/` `entity/` at the top level, this is the
same set of layers with the nesting the other way round: **module first, then layer**.

The reason is the one thing a top-level layout cannot give you. With every controller in one
package, nothing prevents `OrderController` from reaching into stock rows directly; the coupling is
invisible until the day you try to split something out. Here, `order` may only touch
`inventory`'s public API, `@ApplicationModule(allowedDependencies = ...)` states exactly which
modules it may touch, and `ModularityTest` fails the build when the code and that declaration
disagree. `ArchitectureTest` enforces the layering *within* a module on top of that — a controller
that imports an entity does not compile past the test suite.

`domain/` is the layer that has no equivalent in the classic layout, and it is where the business
rules live: pure objects with no framework on them, so `StockPackageTest` runs in milliseconds with no
database and no Spring context.

### What `common` already provides

Do not rebuild any of this. [`docs/adding-a-module.md`](docs/adding-a-module.md) is the full table;
the short version:

| | |
|---|---|
| `domain` | `Money`, `Sku`, `AggregateRoot`; `BusinessCalendar` (the Vietnam day of an instant) and `BusinessHours`, the one working calendar (Mon–Sat 08:00–17:30, no holidays): N working hours / days on, working days, the next working day at a time |
| `id` | `Identifiers.newId()` — time-ordered UUIDv7, so inserts append instead of scattering the index |
| `persistence` | `BaseEntity`, `SoftDeletableEntity`, `MoneyEmbeddable`, `SkuConverter`, `BaseJpaRepository`, `Specs`, `Pages`, `SortWhitelist` |
| `security` | permission matrix **and** row-level `DataScope` — `ScopedEntity` + `ScopedJpaRepository`; permissions resolved per request, not read from the token (ADR-0008) |
| `cache` | Redis, per-cache TTLs in `CacheNames`, `TransactionalCacheEvictor`, survives a Redis outage |
| `idempotency` | any request carrying `Idempotency-Key` becomes safe to retry |
| `ratelimit` | `@RateLimit` on an endpoint, Redis token bucket |
| `audit` | `@Auditable` → append-only `platform.audit_log`, split retention |
| `export` | `XlsxTable` — every Excel export: streamed (SXSSF), typed cells in Vietnam time, text never a formula, at most 50,000 rows a sheet (`EXPORT_TOO_LARGE`); `ExportResponses` hands the file over as a never-cached attachment |
| `document` | `BusinessDocument` — the A4 layout of every paper the company sends or signs (quotation, contract and its appendix and liquidation, delivery record, loading sheet, production slip and instruction, payment and refund confirmations, debt reconciliation, invoice agreement, the 01-VT receipt voucher): three heads (Quốc hiệu, the company's letterhead with its logo, an accounting voucher's "Mẫu số"), justified paragraphs, labelled fields, ruled tables that repeat their header over pages, summary rows, signature blocks headed by the signatory's title, figures (a diagram, a barcode) between the blocks, "Trang x/y", a draft watermark. `DocumentParts` for what every paper draws the same way (the heads, a party's block, a total in words). Tinos in four styles (`DocumentFonts`, OFL), `DocumentFormats` for money and dates, `SellerLetterhead` for the company (`stockflow.seller.*`). Do not draw a business paper with `PrintedDocument` or `FormDocument`, and do not write a second layout |
| `storage` | `FileStorage` port, S3/MinIO and local, content-type allow-list with magic-number check; `ImageDimensions` (upright size from the header, ≤ 40 MP) |
| `lock` | `DistributedLock`, and ShedLock so `@Scheduled` is safe on more than one instance |
| `http` | `RestClientFactory` — timeouts, correlation propagation, call logging |
| `validation` | `@ValidSku`, `@VietnamPhone`, `@NotBlankTrimmed` |
| `web` | correlation ids, request logging, per-route body caps (`stockflow.web.body-limits`, 413 before anything reads the body), one exception handler for the whole platform |
| `json` | `CanonicalJson` — RFC 8785, the byte-for-byte JSON a browser's `JSON.stringify` with sorted keys produces, for checksums both sides compute |
| `api` | the response envelope: `fieldErrors` a form can place, `correlationId` for support |
| `i18n` | Vietnamese by default, English on `Accept-Language`; every `ErrorCode` translated |
| `config` | Jackson, async MDC propagation, OpenAPI + JWT, locale, MVC, clock |

### And the parts that are not Java

| | |
|---|---|
| `Dockerfile` | multi-stage, layered, non-root, container-aware JVM flags |
| `logback-spring.xml` | readable in dev, JSON with queryable `correlationId` everywhere else |
| `application-prod.yml` | no secrets, no defaults on credentials — a missing one fails startup |
| `.env.example` | every variable, with what breaks if it is wrong |
| `.github/workflows/build.yml` | compile → boundaries → tests → image; migrations checked append-only |
| `.editorconfig`, `.mvn/wrapper` | one style and one Maven version for five people |

Every module has the same shape — see [The layers, and where they live](#the-layers-and-where-they-live)
above for the annotated version:

```
inventory/
├── package-info.java        @ApplicationModule(allowedDependencies = {"warehouse :: api"})
│
├── api/                     @NamedInterface("api") · the only package other modules may import
│
└── internal/                invisible to every other module
    ├── domain/              aggregates, value objects, ports · no Spring, no JPA
    ├── service/             application services, listeners, schedulers · transaction boundary
    ├── repository/          Spring Data repositories, port adapters, mappers
    ├── entity/              JPA entities · the table mapping, nothing else
    └── controller/          REST controllers and their DTOs
```

Dependencies point inwards: `controller → service → domain`, and `repository → entity → domain`.
`api` depends on none of them. `ArchitectureTest` enforces each arrow.

---

## The two rules that make it work

### 1. `internal` is genuinely private

```java
// order/internal/service/OrderServiceImpl.java
import com.stockflow.inventory.api.InventoryService;             // ✅ the published port
import com.stockflow.inventory.internal.domain.StockPackage;     // ❌ ModularityTest fails the build
```

The compiler allows both — it is all one jar. The build does not.

### 2. Direct call, or event?

| | Direct call | Event |
|---|---|---|
| **When** | you need the result inside your transaction | you are announcing a fact |
| **Coupling** | caller declares the dependency | publisher knows nobody |
| **Example** | `order → inventory.holdAtWarehouse()` | `payment` publishes `PaymentReceiptRecorded` |

`order → inventory` is a call: a hold without its order, or an order whose hold was lost, is a bug, so the two must commit
together. `payment → order` is an event: payment succeeded whatever order does next, and a direct
call would create a cycle, since order already listens to payment.

---

## The central claim, and its test

Holding an order's stock is **one transaction** with the order (`ShippingWarehouseService.choose`, once Sales
picks the shipping warehouse of an order drawn up from an accepted quote; there is no checkout since team plan
5-2 and 4B-10):

```java
@Transactional
public Coverage choose(UUID orderId, UUID warehouseId, UUID by) {
    Order order = lockOrder(orderId);
    inventory.prepareReservation(skus);                     // SKU advisory locks, sorted
    for (OrderLine line : stillShort) {
        HoldStockResult r = inventory.holdAtWarehouse(...); // joins THIS transaction
        order.holdMore(line.id(), r.reservationIds());
    }
    return coverage(repository.save(order));
}
```

(`reservationIds`, plural: a line is often held from several cartons, and each carton is a separate hold.
Keeping only the first would release part of the stock on cancellation and leave the rest held.)

Under the microservices design this same step needed an outbox row, a Kafka topic, an idempotent
consumer, two response events, a saga state row, a timeout, and a compensating release — and still
left a window in which an order existed with no stock behind it.

---

## Tests

| Class | What it protects |
|---|---|
| `ModularityTest` | module boundaries, declared dependencies, absence of cycles — **the most important file here** |
| `ArchitectureTest` | layering inside a module, plus the traps in the shared base: a soft-deletable entity without `@SQLRestriction`, a scoped entity behind an unscoped repository, a cache named by string literal, a random UUID used as a primary key, a `@Scheduled` job without `@SchedulerLock`, a proxied method that is not public |
| `BaseLayerRegressionTest` | the base-layer defects found in review — entity equality under a lazy proxy, `isNew()` with an application-assigned id, `OWN` scope with no user id, a nested permission guard clearing its caller's scope |
| `StockPackageTest`, `OrderTest`, `StockAllocatorTest` | business rules, as plain unit tests with no container — milliseconds, because the domain has no framework on it |
| `ShippingWarehouseIntegrationTest` | an order and its stock holds commit together, against a real Postgres |
| `RepositorySqlQaTest` | every adversarial script in `tools/db/qa/` and the orphan check, on a freshly migrated database with the demo seed |
| `InventoryModuleTest` | inventory boots **alone**, with the other thirteen modules absent |
| `MessageBundleTest` | every `ErrorCode` is translated in both bundles, and they agree |
| `ApiEnvelopeTest` | the response shape every client depends on |

Test support in `support/`: `PostgresContainer`, `RedisContainer` (needed for the Lua in the rate
limiter and the lock), `TestUsers` and `WithCurrentUser` for exercising `DataScope` below the HTTP
layer, `RecordedEvents`, `Await`.

```bash
mvn test                              # everything
mvn test -Dtest=ModularityTest        # just the boundaries
mvn verify                            # tests plus the JaCoCo report
```

`tools/verify.py` is a dependency-free static pass over the source tree — package↔directory, module
boundaries, `allowedDependencies`, `@Scheduled` without `@SchedulerLock`, proxied methods that are
not public, and a dozen more. It needs no Maven and no network, runs in under a second, and is the
cheapest thing to put in a pre-commit hook:

```bash
python3 tools/verify.py
```

`ModularityTest` is the one to run after any change to a module's package layout,
`allowedDependencies`, or `@NamedInterface` — it is what actually resolves `"inventory :: api"`
against the code, and nothing else in the build will notice if that resolution is wrong.

Integration tests need Docker running, for Testcontainers.

`.mvn/wrapper/maven-wrapper.properties` pins Maven 3.9.9 for the team. The wrapper *scripts* are not
committed — generate them once and commit them if you want `./mvnw`:

```bash
mvn wrapper:wrapper -Dmaven=3.9.9 -DdistributionType=only-script
```

`ModularityTest.generateDocumentation()` writes C4 diagrams, PlantUML and a per-module canvas to
`target/spring-modulith-docs`. Generated from the code, so it cannot drift from it — which is also
why the report's architecture diagrams come from there rather than from a drawing tool.

---

## CI & quality checks

Workflows live in `.github/workflows/`; every pull request runs them.

| Check | Workflow | Required to merge | What it does |
|---|---|---|---|
| `build` | `build.yml` | **yes** | `tools/verify.py`, compile, `ModularityTest` + `ArchitectureTest`, the full test suite with Testcontainers, append-only migration check, JaCoCo coverage summary |
| `Analyze (actions)`, `Analyze (java-kotlin)` | `codeql.yml` | no | CodeQL static analysis (also weekly) |
| Trivy image scan | `build.yml`, `docker` job | no (push to `develop` only) | scans the pushed image for fixable CRITICAL/HIGH vulnerabilities and uploads the result to the Security tab. Warning-only for the first week, then it blocks the deploy |
| SonarQube Cloud analysis | `build.yml`, last step of `build` | no | code quality and coverage (from the JaCoCo XML, tests are not run twice). Warning-only for the first week. **Skipped until Sonar is set up** |

**Setting up SonarQube Cloud** (repository admin, once):

1. Import the repository in SonarQube Cloud (organization `kltn-fa26`). The project key must be
   `KLTN-FA26_be-backoffice-stockflow-commerce`, which is what `pom.xml` expects.
2. Repository secret `SONAR_TOKEN`: the project's analysis token.
3. Repository variable `SONAR_ORGANIZATION`: `kltn-fa26`.
4. Turn off "Automatic Analysis" for the project in SonarQube Cloud, otherwise it conflicts with the
   CI analysis.

Until both exist the Sonar step prints a notice and is skipped, and the build stays green.

**No Dependabot.** Dependency versions are held still while the codebase is stabilised:
`.github/dependabot.yml` is removed and Dependabot security-fix pull requests are turned off in the
repository settings (vulnerability alerts stay on, in the Security tab). Upgrade a dependency by hand,
in its own pull request, when there is a reason to.

---

## Database conventions

One database, `stockflow`; one schema per module. Three rules, and the reasoning is in
[ADR-0005](docs/adr/0005-modular-monolith.md) and [ADR-0007](docs/adr/0007-cross-schema-foreign-keys.md):

1. A module writes **only its own schema**.
2. **A reference to another module's row is a real foreign key** (ADR-0007, replacing ADR-0005's
   "plain UUID columns"): single-column, `ON DELETE RESTRICT`, deferred where the referencing row is
   written first. The database refuses a dangling order id; the code still validates first.
3. **No JOIN crosses a schema.** Need another module's data? Call its service.

Rule 2 gives up the option of extracting a module without first dropping its incoming keys, and
buys referential integrity the database enforces on every code path.

Migrations are timestamped, `V20261112000100__inventory_stock.sql`, not `V2__`. With five people
committing in parallel, sequential numbers collide constantly. Everything up to 2026-11-11 is one file,
`V20261111000000__baseline.sql` (the 270 migrations before it were squashed while every database held demo
data only; git history keeps them), and the demo seed one more, `db/demo/V20261111000001__demo_seed.sql`.

Spring Modulith's `event_publication` table lives on the default search path rather than in a
schema of its own: the JPA event registry maps it to an unqualified name, and moving it would leave
`ddl-auto: validate` hunting for a table that is not where the entity says it is.

Invariants are stated **twice** on purpose — once in the aggregate, once as a `CHECK`. The domain
produces the good error message; the database is what a bad migration or a manual `UPDATE` cannot
talk its way past. "One live allocation per carton" is the anti-overselling rule, and it is enforced in both
places: `StockPackage.allocate` and `uk_stock_reservation_live_carton`.

---

## Where to start reading

1. [`docs/adr/0005-modular-monolith.md`](docs/adr/0005-modular-monolith.md) — the decision and its price
2. `inventory/` — the reference module, fully implemented through all four layers
3. `order/internal/service/ShippingWarehouseService.java` — the saga collapse, with the distributed version described in ADR-0005 and why it still holds in [ADR-0010](docs/adr/0010-rescope-b2b-printed-goods.md)
4. [`docs/adding-a-module.md`](docs/adding-a-module.md) — the recipe for the next module, and what not to rebuild
5. The kltn-docs repository (`docs/`) — the current business analysis; `docs/business-design/` is the pre-rescope version, marked superseded
6. `ModularityTest` — the twenty lines that keep all of the above true
7. [`docs/assistant-design.md`](docs/assistant-design.md) (Vietnamese) — the back-office AI assistant: its 15 read-only
   tools, each guarded exactly as the screen it mirrors, the roles that may use them, and its rule search over the
   kltn-docs snapshot in `docs/kltn-snapshot/`; [ADR-0014](docs/adr/0014-assistant-tool-calling-agent.md) is the decision
