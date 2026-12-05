# Real cartons on the warehouse 3D map — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Draw every real carton (count, LPN, size) on the warehouse 3D map from two new batch endpoints, in a reference arrangement, hiding bins under a blind count.

**Architecture:** BE `BinPackingService` gains `ofWarehouse` / `ofShelf` over a shared per-bin assembly that `ofBin` also uses; reads are batched (bins, cartons, loads, trip holds, blind-count mask). FE replaces the fake grid `cartonParts` with a pure `packedCartonParts` fed by two React Query hooks.

**Tech Stack:** Spring Boot 3.5 / Java 21 / JdbcTemplate + JPQL; Next.js + React Three Fiber, TanStack Query, zod, Vitest.

**Spec:** `docs/superpowers/specs/2026-12-05-warehouse-map-real-cartons-design.md`

## Global Constraints

- Endpoints: `GET /api/v1/inventory/stock-packages/bin-packing/warehouse?warehouseId=` and `.../bin-packing/shelf?warehouseId=&shelfCode=`, response `{ "bins": [BinPackingResponse + countHidden] }`.
- Permission `inventory-stock-packages:READ`; `WarehouseScope.requireWarehouse(warehouseId)`.
- `ofBin`, `ofTask`, the packer and the one-bin dialog behave exactly as before.
- No migration, no new permission. No Vietnamese in Java. FE text in `constants/labels-warehouse-map.ts`.
- FE: no cartons invented — no fallback grid; nothing drawn while loading, on error, or without permission.

## Review Focus

- A bin under a blind count, seen by a counter: nothing placed, `countHidden=true`, no `fillPercent` (Task 2 test).
- Open putaway trips holding several bins: the number of location lookups does not grow (Task 1 test).
- A north-facing or rotated shelf: carton label faces the aisle and cartons stay inside the bin footprint (Task 4 test).
- Warehouse outside scope → 403; unknown shelf code → empty bins, not 500 (Task 3 test).
- A bin with no size (`drawable=false`) or with `left` cartons: drawn partially, counted in the focus card (Task 4/5 tests).

---

### Task 1: BE — batch location lookup for trip holds

**Files:** Modify `warehouse/api/WarehouseService.java`, `warehouse/internal/service/WarehouseServiceImpl.java`, `warehouse/internal/repository/LocationLookupRepository.java`, `LayoutReadRepositoryAdapter.java`, `inventory/internal/service/BinSuggestionInputs.java`. Test: `BinSuggestionInputsTest` (new, Mockito).

**Interfaces:** Produces `List<StorageLocationView> WarehouseService.findLocationsById(Collection<UUID> ids)` (one query, same select as `findByLocationCodes` with `loc.id in :ids`).

- [ ] Test: `heldByTripsLooksLocationsUpOnce` — three holds in three bins → `findLocationsById` called once, `findLocation(UUID)` never; result codes equal the three bins.
- [ ] Implement; `heldByTrips` maps ids → views from one call.
- [ ] Run `mvn test -Dtest='BinSuggestionInputsTest,Putaway*Test'`.

### Task 2: BE — `BinPackingService.ofWarehouse / ofShelf`

**Files:** Modify `inventory/internal/service/BinPackingService.java`. Test: `BinPackingServiceBatchTest` (new, Mockito).

**Interfaces:**
- Consumes `WarehouseCapacities.binsOf(UUID)` (codes + `shelfCode`), `WarehouseService.findLocations(codes)` (sizes), `BinOccupancyQuery.cartonsIn/loadsOf`, `BinSuggestionInputs.heldByTrips`, `BlindCountQueries.hiddenFromCaller`.
- Produces `List<BinPackingView> ofWarehouse(UUID warehouseId)`, `List<BinPackingView> ofShelf(UUID warehouseId, String shelfCode)`; `BinPackingView` gains `boolean countHidden` (false from `ofBin` / `ofTask`).

- [ ] Tests: (a) 1 bin vs 5 bins → each batched collaborator called exactly once; (b) a bin whose carton is hidden → `countHidden`, empty placed/left, null `fillPercent`, other bins unaffected; (c) `ofWarehouse` omits a bin with nothing, `ofShelf` keeps it; (d) a bin's view from `ofWarehouse` equals `ofBin` for it (same placed list).
- [ ] Implement with one private per-bin assembly used by `ofBin` too; bins ordered by location code; INACTIVE excluded (binsOf already does).
- [ ] Run `mvn test -Dtest='BinPackingService*Test'`.

### Task 3: BE — endpoints + DTO

**Files:** `StockPackageController.java`, `dto/BinPackingResponse.java` (+`countHidden`), new `dto/BinPackingsResponse.java` (`List<BinPackingResponse> bins`), `StockPackageWebMapper.java`. Test: extend `BinPackingHttpTest`; `PermissionMatrixTest` if it enumerates routes.

- [ ] Tests: warehouse endpoint returns the task's suggested bin area of HCM with `placed` items carrying `widthMm > 0`; shelf endpoint for that bin's shelf contains it; outsider → 403; unknown shelf → 200 `bins: []`.
- [ ] Implement handlers (public, `@RequiresPermission(STOCK_PACKAGES, READ)`), literal paths before `/{lpn}`.
- [ ] Run `tools/verify.py`, `mvn test -Dtest='BinPackingHttpTest,PermissionMatrixTest,ModularityTest,ArchitectureTest'`.

### Task 4: FE — data + pure mapping

**Files:** `constants/bin-packing.ts` (`warehouse`, `shelf` paths), `features/warehouse-map/api-cartons.ts`, `queries.ts`, `cartons-3d.ts` (+ test), `lib/domain/bin-packing.ts` (`countHidden` optional default false), `lib/api/mock-routes-bin-packing.ts`.

**Interfaces:** `getWarehousePacking(warehouseId)`, `getShelfPacking(warehouseId, shelfCode)` → `BinPacking[]`; `useWarehousePacking(warehouseId, enabled)`, `useShelfPacking(warehouseId, shelfCode | null, enabled)` → `{ packing: Map<string, BinPacking> | null, isError }`; `packedCartonParts(shelf, packing) → CartonPart[]` (`CartonPart` gains `kind?`).

Mapping (shelf-local metres, bin footprint `f`): `w = widthMm/1000, l = lengthMm/1000, h = heightMm/1000`; pick face south (`faceZ = footprint.length`): `lx = f.x + xMm/1000 + w/2`, `lz = f.y + f.length - yMm/1000 - l/2`; north-only face: `lx = f.x + f.width - xMm/1000 - w/2`, `lz = f.y + yMm/1000 + l/2`; `y = levelFloorY(level) + (PALLET ? R.pallet : 0) + zMm/1000 + h/2`; world via `shelfFrame(shelf).toWorld`; yaw as today without noise.

- [ ] Tests: origin carton at front-left corner (south face); x/y/z offsets; north face mirrored; rotated shelf stays inside footprint; PALLET adds pallet height; `countHidden` / non-drawable → no parts; zod parses `{bins:[...]}`.
- [ ] Remove `cartonParts`, `stockByLocation`-only uses stay; delete `useBinCartons` if unused.
- [ ] Mock routes for both paths (reuse `packingOf`).
- [ ] Run `npx vitest run src/features/warehouse-map src/lib/api`.

### Task 5: FE — scene wiring + notices

**Files:** `use-scene-focus.ts`, `ShelvesLayer.tsx`, `Cartons3D.tsx`, `FocusCard.tsx`, `StockNotice.tsx`, `constants/labels-warehouse-map.ts`.

- [ ] Overview: `Cartons3D` with warehouse packing, STANDING only, plain material. Shelf: shelf packing, textured + LPN, RESERVED translucent.
- [ ] FocusCard: "N ô đang kiểm kê — không hiện thùng", "N thùng không vẽ được"; StockNotice: packing failed. Note: "Vị trí thùng trong ô là cách xếp tham khảo; số thùng, mã LPN và kích thước là thật."
- [ ] Run `npx vitest run src/features/warehouse-map`, `npx eslint <changed>`, `pnpm run typecheck`.
- [ ] Screenshot overview + shelf view (mock mode) for the owner.
