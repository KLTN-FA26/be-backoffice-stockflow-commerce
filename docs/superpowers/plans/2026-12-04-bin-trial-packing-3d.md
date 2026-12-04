# Bin Trial Packing and 3D View Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A bin takes a carton only when a deterministic trial packing places every carton in it; the same packing is served read-only and drawn in 3D on putaway suggestions and on a bin's location detail.

**Architecture:** A pure `BinPacker` in `inventory/internal/domain` replaces the free-volume comparison inside `PutawayRanker` and `BinStranding`. Occupancy carries the bin's cartons (one `cartonsIn` read for all candidates). Two GET endpoints return the packing; the FE draws it with a business-free `BinViewer3D`.

**Tech Stack:** Java 21, Spring Boot 3.5, Spring Modulith, JUnit 5/AssertJ, Testcontainers; Next.js, TypeScript, @react-three/fiber + drei, zod, TanStack Query, Vitest + RTL + MSW.

**Spec:** `docs/superpowers/specs/2026-12-04-bin-trial-packing-3d-design.md` (BE repo).

## Global Constraints

- Clearance **10 mm** between cartons and to the bin walls, none vertically; property `stockflow.inventory.bin-packing.clearance-mm`, default `10`.
- Stacking support **100%**: a carton stands on the floor or wholly on top faces of cartons below whose tops are all at its base height.
- Stacking on another SKU is allowed.
- A carton is never laid on its side; turned on the horizontal only when `rotatable`.
- Unmeasured carton: not placed, does not make `fits` false (reason `UNMEASURED`).
- Bin with null clear height: unlimited height. Bin with null width or length: `drawable=false`, `fits=true`, nothing placed.
- Weight rule, ranking order, `takesTheLot`, C24 (moves and put-backs) unchanged. No migration.
- Same inputs → same packing; no randomness, no time budget.
- BE: English identifiers and javadoc (why, not what); no Vietnamese in code. FE: labels in `constants/`, no hex, no `any`, `"use client"` only where needed, 3D via `next/dynamic`.
- Commits: no tool attribution lines (BE `git-commits` skill; FE CLAUDE.md). Commit/push only with the owner's go-ahead.

## Review Focus

1. A bin whose cartons fit by volume but not by arrangement (e.g. 3 cartons 60×60×40 cm in a 1.0 × 1.25 × 0.45 m bin by volume 0.432/0.5625 m³: only 2 stand) — refused, and the 3D shows two placed and the third in `left`. Pinned in Task 1 and Task 3.
2. A bin already over-packed under the old rule — takes nothing more; endpoint answers with standing cartons in `left` (`NO_SPACE`) rather than failing. Pinned in Task 5.
3. Trip reservations: a carton held by another trip counts in the packing (marked `RESERVED`) so two trips cannot both claim the last place. Pinned in Task 3.
4. Exactly-fitting carton: 980 mm wide carton in a 1000 mm bin → refused (980 + 2×10 = 1000 is the limit, so 980 fits, 981 does not). Pinned in Task 1.
5. Many candidates: ranking a warehouse with 300 bins of 20 cartons stays fast. Pinned in Task 1 (perf guard test).

---

## Backend (`/home/user/be-backoffice-stockflow-commerce`)

### Task 1: `BinPacker` — the pure trial packer

**Files:**
- Create: `src/main/java/com/stockflow/inventory/internal/domain/BinPacker.java`
- Test: `src/test/java/com/stockflow/inventory/internal/domain/BinPackerTest.java`

**Interfaces:**
- Produces:
  - `public record BinPacker(int clearanceMm)` with `public Packing pack(CartonFit.Space bin, List<Item> cartons)`
  - `public record Item(String ref, CartonFit.Carton carton)` (nested in `BinPacker`)
  - `public record Placed(String ref, int xMm, int yMm, int zMm, int widthMm, int lengthMm, int heightMm, boolean turned)`
  - `public enum LeftReason { UNMEASURED, NO_SPACE }`, `public record Left(String ref, LeftReason reason)`
  - `public record Packing(boolean drawable, boolean fits, List<Placed> placed, List<Left> left)` with `public static final Packing UNDRAWABLE` (`drawable=false, fits=true`, empty lists)
  - `public boolean fits(CartonFit.Space bin, List<Item> cartons)` = `pack(...).fits()`

- [ ] **Step 1: Write the failing tests** (`BinPackerTest`, packer with clearance 10 unless said):
  - `emptyBinTakesOneCarton`: bin 1.0 × 1.0 × 1.0 m, one 50×50×50 cm → `fits`, placed at (10,10,0).
  - `volumeFitsButArrangementDoesNot`: bin W 1.0, L 1.25, H 0.45 m; three cartons 60×60×40 cm → `fits=false`, 2 placed, 1 `left` `NO_SPACE`.
  - `clearanceIsOnBothWalls`: bin W 1.0 m; carton width 98 cm fits, 98.1 cm does not (length/height ample).
  - `noClearanceVertically`: H 0.80 m, two 40 cm high cartons the bin's footprint → stacked, `fits`.
  - `stacksOnlyOnFullSupport`: bin 1.0 × 0.6 × 1.0; A 40×40×30, B 40×40×20, C 80×40×10 (W×L×H in cm, footprints side by side need W ≥ 0.9) → C is not placed on A+B tops (different heights) and lands on floor or is left; assert no placed carton has z>0 unless its footprint lies within tops at exactly z.
  - `turnsOnlyRotatable`: bin W 0.5 L 1.0; carton 90×40 (length×width) rotatable → placed `turned=false`, not-rotatable 40×90 → left; rotatable 40×90 → `turned=true`.
  - `neverOnItsSide`: carton height 60 cm in H 0.5 m → left even if its length is 40.
  - `unmeasuredIsLeftButDoesNotFail`: one measured + one `Carton.UNMEASURED` → `fits=true`, left has `UNMEASURED`.
  - `legacyBinHasNoHeightLimit`: `usableHeightM` null → tall stack fits.
  - `binWithoutFootprintIsUndrawable`: width null → `Packing.UNDRAWABLE`.
  - `deterministic`: same input in shuffled list order → identical `Packing`.
  - `placementsNeverOverlapAndStayInside`: property-style loop over 200 seeded random sets (fixed `new Random(42)`) asserting no two placed boxes, inflated by clearance on x/y, overlap and all lie within the bin.
  - `fastEnough`: 300 packings of 20 mixed cartons complete in < 1 s (guard, not a benchmark).

- [ ] **Step 2: Run, expect compile failure.** `mvn test -Dtest='BinPackerTest' -Dsurefire.failIfNoSpecifiedTests=false`

- [ ] **Step 3: Implement `BinPacker`.** Algorithm (not determined by the tests, so fixed here):
  - Work in integer mm (`cm × 10`, rounded up; bin `m × 1000`, rounded down). x = bin width, y = bin length, z = up.
  - Clearance as inflation: usable bin is `W − c` by `L − c` from origin (c, c); each carton occupies `(w + c) × (l + c)` on the floor plan. Report `xMm, yMm` of the real carton (inflated origin + 0; first carton at (c, c)).
  - Sort measured items by footprint area desc, then height desc, then `ref` asc.
  - Extreme points, starting with (c, c, 0). For each item: candidate points sorted by z, y, x; orientations `[as given]` then `[turned]` if rotatable and l ≠ w. First (point, orientation) that is inside the bin (height check only when H non-null), overlaps no placed inflated box, and is supported wins. Supported: z = 0, or the sum of intersection areas of its real footprint with the real top faces of placed boxes whose top == z equals its footprint area. After placing, add points (x + w + c, y, z), (x, y + l + c, z), (x, y, z + h); drop duplicates.
  - No candidate → `Left(ref, NO_SPACE)`. `fits` = no `NO_SPACE` in left.
  - Javadoc: why (06 BR-19 as changed 2026-12-04), the 10 mm / 100% / any-SKU decisions, and that the database cannot state it (the accepted exception to "every invariant twice").

- [ ] **Step 4: Run, expect PASS.** Same command.

- [ ] **Step 5: Commit** `feat(inventory): add a deterministic trial packer for bins`.

### Task 2: clearance setting

**Files:**
- Create: `src/main/java/com/stockflow/inventory/internal/service/BinPackingProperties.java` (`@ConfigurationProperties("stockflow.inventory.bin-packing")`, record with `int clearanceMm` default 10, `@Validated @PositiveOrZero`)
- Create: `src/main/java/com/stockflow/inventory/internal/service/BinPackingConfig.java` — `@Bean BinPacker binPacker(BinPackingProperties)`
- Modify: `src/main/resources/application.yml` under `stockflow.inventory` (line ~545): `bin-packing: clearance-mm: ${BIN_PACKING_CLEARANCE_MM:10}` with a one-line comment citing the 2026-12-04 decision.
- Test: extend an existing inventory context test or add `BinPackingConfigTest` (`@SpringBootTest` slice not needed — `ApplicationContextRunner` with the properties) asserting default 10 and override 0.

- [ ] Steps: failing test → implement → `mvn test -Dtest='BinPackingConfigTest'` PASS → commit `feat(inventory): make bin packing clearance configurable`.

### Task 3: the putaway room rule becomes the packing

**Files:**
- Modify: `inventory/internal/domain/PutawayRanker.java` — `Occupancy` gains `List<BinPacker.Item> cartons` (EMPTY → `List.of()`); `rank(...)`, `refusal(...)`, `fits(...)` take a `BinPacker packer` as first parameter; `NO_ROOM` when `!packer.fits(bin.size(), occupancy.cartons() + needs-as-items)` (new items ref `"incoming-<i>"`); the free-volume comparison is removed from `refusal` (volume kept in `Suggestion` and ordering). Weight unchanged.
- Modify: `inventory/internal/repository/BinOccupancyQuery.java` — `BinContents` gains `List<BinPacker.Item> cartons`; `toOccupancy` passes them. Fill them from one `cartonsIn(codes)` call in `BinSuggestionInputs.occupancy` (not inside `contentsOf`'s SQL), leaving out `leaveOut` ids. Item ref = LPN.
- Modify: `inventory/internal/service/BinSuggestionInputs.java` — `Reserved` gains `CartonFit.Carton carton` and `String lpn`; `heldByTrips` fills them (`needsOf` for the held cartons, LPN from `CartonLoad` — add `lpn` to `CartonLoad` and its SQL); `occupancy(...)` appends reserved cartons to the bin's items.
- Modify callers to pass the `BinPacker` bean: `PutawayService` (suggest, hand-chosen check ~line 339), `PutawayTripService` (line ~240 builds `Reserved` with the carton), `MoveSuggestionService` (line ~128).
- Tests: `PutawayRankerTest` (update signatures; add `refusesBinWhoseVolumeFitsButArrangementDoesNot`, `reservedCartonTakesItsPlace`, `weightStillRefuses`), `BinOccupancyQueryIntegrationTest` / `BinOccupancyGroupIntegrationTest` (cartons carried), a new `PutawayPackingIntegrationTest`: with `DemoData`/`CartonStationSupport`, a bin holding two 60×60×40 cartons refuses the third on confirmation with `LOCATION_CAPACITY_EXCEEDED` and drops out of the task's suggestions, while the free volume would have allowed it.

- [ ] Steps: update/add tests → run `mvn test -Dtest='PutawayRanker*Test,BinOccupancy*Test,Putaway*IntegrationTest,MoveSuggestion*Test' -Dsurefire.failIfNoSpecifiedTests=false` (expect failures) → implement → same run PASS → `PYTHONUTF8=1 python -X utf8 tools/verify.py` → commit `feat(inventory): judge bin room by trial packing`.

### Task 4: bin resize guard packs too (06 BR-23)

**Files:**
- Modify: `inventory/internal/service/BinStranding.java:79-98` — replace the summed-volume check with `packer.pack(space, items)`; every `NO_SPACE` carton → `Stranded(code, lpn, Why.OVER_VOLUME)` (keep the enum constant and the error code; update javadoc: "no longer packs"). Inject `BinPacker`.
- Test: existing `BinStranding`/`UomConversion` tests updated; add `resizeRefusedWhenCartonsNoLongerPack` (volume still enough, arrangement not).

- [ ] Steps: test → fail → implement → `mvn test -Dtest='BinStranding*Test,UomConversion*Test,*BinResize*Test' -Dsurefire.failIfNoSpecifiedTests=false` PASS → commit `feat(inventory): refuse a resize that leaves a bin unpackable`.

### Task 5: packing endpoints

**Files:**
- Create: `inventory/internal/service/BinPackingService.java` (`@Transactional(readOnly = true)`, public methods):
  - `BinPackingView ofBin(String locationCode)` — location must be a BIN (else `LOCATION_NOT_FOUND`); `WarehouseScope.requireLocation`; items = standing (`STANDING`) + trip holds in that bin (`RESERVED`).
  - `BinPackingView ofTask(UUID taskId, String locationCode)` — task found (else `PUTAWAY_TASK_NOT_FOUND` as `PutawayService`), bin in the task's warehouse, same items as the ranker (task carton left out of standing, `heldByTrips(warehouseId, taskId)`), plus the task's carton `INCOMING`.
  - `record BinPackingView(String locationCode, BigDecimal widthM, BigDecimal lengthM, BigDecimal heightM, boolean drawable, boolean fits, BigDecimal fillPercent, List<PlacedCarton> placed, List<LeftCarton> left)`; `PlacedCarton(lpn, sku, kind, x/y/z/width/length/height mm, turned)`, `LeftCarton(lpn, sku, reason)`, `enum Kind { STANDING, RESERVED, INCOMING }`. `fillPercent` = Σ placed volume / bin volume × 100, 1 decimal, null when height unknown.
- Create: `inventory/internal/controller/BinPackingController.java` — `GET /api/v1/inventory/bins/{locationCode}/packing`, `@RequiresPermission(resource = InventoryResources.STOCK_PACKAGES, action = Action.READ, scope = DataScope.WAREHOUSE)` (the location detail page already needs this to list cartons).
- Modify: `inventory/internal/controller/PutawayController.java` — `GET /{taskId}/suggestions/{locationCode}/packing`, `PUTAWAY_TASKS` READ WAREHOUSE.
- Create: `inventory/internal/controller/dto/BinPackingResponse.java` (+ mapper method), JSON field names as in the view.
- Tests: `BinPackingHttpTest` (200 shape; `INCOMING` present; over-packed bin answers with `left` `NO_SPACE`; area code → 404; other warehouse scope → 403); `PermissionMatrixTest`.

- [ ] Steps: tests → fail → implement → `mvn test -Dtest='BinPacking*Test,PermissionMatrixTest,ModularityTest,ArchitectureTest' -Dsurefire.failIfNoSpecifiedTests=false` PASS → commit `feat(inventory): serve the trial packing of a bin`.

### Task 6: notes in the repo

- Modify: `CLAUDE.md` §4 Putaway paragraph — "a bin must fit the carton and its volume" → trial packing (10 mm, full support, any SKU), the two endpoints, `BinStranding`.
- Modify: `PutawayRanker` class javadoc (rule list) to match.
- Commit `docs: record trial packing as the putaway room rule`.

The kltn-docs change (05 BR-03, 06 BR-19, 06 §4.4, 05 §4.3, glossary "Xếp thử") is proposed to the owner in chat first (docs repo Rule 2) and done only after approval, on branch `claude/festive-ride-vbumo5` of `/home/user/docs`.

## Frontend (`/home/user/fe-backoffice-stockflow-commerce`)

### Task 7: `BinViewer3D` (business-free)

**Files:**
- Move: `features/warehouse-map/components/map/scene3d/carton-texture.ts` and `lpn-label.ts` (+ test) → `components/backoffice/three/`; update imports in warehouse-map.
- Create: `components/backoffice/bin-viewer/BinViewer3D.tsx`, `bin-scene.ts` (pure: mm → scene units, camera presets front/top/iso), `bin-scene.test.ts`, `BinViewer3D.test.tsx`.
- Props: `{ bin: { widthMm; lengthMm; heightMm: number | null }; cartons: readonly { id; label; xMm; yMm; zMm; widthMm; lengthMm; heightMm; tone: "standing" | "reserved" | "incoming" }[]; heightPx?: number }`. Frame drawn as thin edges (null height → frame to the tallest carton + a dashed top). Reserved = transparent; incoming = highlighted with `--dot-info`; colors from CSS tokens (pattern of `useSceneTheme`). Orbit controls, three view buttons.
- Tests: `bin-scene` maps a carton at (10,10,0) 500 mm to the expected position/size; component renders the "chỉ minh hoạ" caption and view buttons (mock Canvas as `VehicleViewer3D.test.tsx` does).

- [ ] Steps: tests → implement → `npx vitest run src/components/backoffice/bin-viewer src/features/warehouse-map` → `npx eslint <files>` → `pnpm run typecheck` → commit `feat: add a read-only 3D viewer of a bin's cartons`.

### Task 8: putaway — "Xem 3D" per suggested bin

**Files:**
- Modify: `features/putaway/schemas.ts` (`BinPackingDto` zod), `types.ts`, `api.ts` (`getSuggestionPacking(taskId, locationCode)`), `queries.ts` (`putawayKeys.packing(taskId, code)`, `useSuggestionPacking`, enabled when dialog open).
- Modify: `components/backoffice/SlottingSuggestionList.tsx` — optional `rowAction?: (locationCode: string) => ReactNode`.
- Create: `features/putaway/components/detail/BinPackingDialog.tsx` — dialog: verdict line ("Lọt" / "Không lọt"), fill %, `BinViewer3D` (dynamic import, skeleton), list of `left` cartons with reason labels, error + retry; `drawable=false` → message "Ô kệ chưa khai kích thước".
- Modify: `PutawaySuggestionsSection.tsx` — "Xem 3D" button per row → dialog.
- Labels in `constants/` (`PUTAWAY_DETAIL_LABELS.packing…`); MSW handler + mock-adapter route for the endpoint (fixture with all three kinds and a `left`).
- Tests: dialog shows verdict and left list from fixture; button per suggestion opens it and calls the endpoint with the row's code; zod contract test on the fixture.

- [ ] Steps: tests → implement → `npx vitest run src/features/putaway src/components/backoffice` → eslint → typecheck → commit `feat(putaway): show a suggested bin's trial packing in 3D`.

### Task 9: location detail — "Xem 3D" for a bin

**Files:**
- Modify: `features/warehouse-map/schemas.ts`/`types.ts`/`api.ts`/`queries.ts` — `getBinPacking(locationCode)`, `useBinPacking`.
- Create: `features/warehouse-map/components/locations/detail/LocationPackingDialog.tsx` (same content as Task 8's dialog; share the presentational body by putting it in `components/backoffice/bin-viewer/BinPackingBody.tsx`, props only, and use it from both dialogs).
- Modify: `LocationDetail.tsx` — button "Xem 3D" in the header actions, only for BIN locations and when `STOCK_PACKAGE_PERMISSIONS` read is granted.
- Tests: button hidden for an area and without permission; opens dialog and renders verdict.

- [ ] Steps: tests → implement → `npx vitest run src/features/warehouse-map/components/locations` → eslint → typecheck → commit `feat(warehouse-map): show a bin's packing in 3D on its detail page`.

### Task 10: full verification

- [ ] BE: `PYTHONUTF8=1 python -X utf8 tools/verify.py`; `mvn test -Dtest='BinPacker*Test,BinPacking*Test,PutawayRanker*Test,BinOccupancy*Test,Putaway*IntegrationTest,MoveSuggestion*Test,BinStranding*Test,UomConversion*Test,PermissionMatrixTest,ModularityTest,ArchitectureTest' -Dsurefire.failIfNoSpecifiedTests=false` — all green.
- [ ] FE: `pnpm run validate` (build, lint, typecheck, test) — paste the output; separate pre-existing failures (stash check) from ours.
- [ ] `graphify update .` in the FE repo.
- [ ] Report which tests ran; ask the owner before committing/pushing.
