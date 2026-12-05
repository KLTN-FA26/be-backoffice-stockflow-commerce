# Real cartons on the warehouse 3D map — design

Owner request 2026-12-05 (this conversation): the warehouse 3D map draws each carton that really stands in a bin, at
its real size, instead of illustrative boxes. Plain boxes are fine; the data must be real. Approach A chosen (one
endpoint for the whole warehouse) plus one endpoint per shelf for the shelf detail view.

## Intent

The map's cartons are invented today (`fe: features/warehouse-map/cartons-3d.ts → cartonParts`): every carton one size
(`WAREHOUSE_MAP_3D.cartonHeight`), laid on a fixed 2×1 / 2×2 grid per bin, their count derived from units on hand divided
by a constant (`cartonUnits`). Even when a shelf is focused and real LPNs are read, they are placed on that fake grid.
The owner wants what is on screen to be true: how many cartons, which ones, and how big. Meanwhile the backend already
knows exactly that and can arrange them: `BinPackingService.ofBin` (decision 2026-12-04, spec
`2026-12-04-bin-trial-packing-3d-design.md`) returns every carton of a bin with its real size in mm and a position from
`BinPacker`, drawn today only in the one-bin dialog (`BinViewer3D`).

Owner answers in this conversation:
- Positions inside a bin are **for reference only**. They are one arrangement that exists, not where the cartons stand
  (never stored; the 2026-12-04 non-goal holds). Count, LPN, SKU and size are real.
- No N+1: a new batch endpoint, not one call per bin.
- Blind counts (kltn-docs 20 BR-07) are respected (owner chose option a, 2026-12-05): a carton under a blind count is
  not drawn for a caller who may not see the books; the bin says it is being counted.

## Goals

1. `GET /api/v1/inventory/stock-packages/bin-packing/warehouse?warehouseId=` — every bin of a warehouse with its packed
   cartons, in a **constant number of SQL statements** whatever the number of bins.
2. `GET /api/v1/inventory/stock-packages/bin-packing/shelf?warehouseId=&shelfCode=` — the same for the bins of one shelf,
   for the shelf detail view (loaded when a shelf is focused).
3. FE overview: real cartons in every bin, drawn as plain boxes at their real size and arranged position.
4. FE shelf view: the same cartons, textured, with their real LPN label — replacing today's one-request-per-bin
   `useBinCartons` (itself an N+1 on the client).
5. The map says positions are a reference arrangement (next to the existing "chỉ mang tính trực quan", BR-05).

## Non-goals

- Positions stored, measured or imposed — unchanged from 2026-12-04.
- Cartons in **areas** (STAGING, DISPATCH, QUARANTINE, RECEIVING, OVERFLOW). An area has no capacity and no packer
  (06 BR-19); first version draws shelves only. A later step may stack area cartons on the FE by real size.
- Any change to the packer, the putaway rule, `ofBin` / `ofTask`, or the one-bin dialog.
- No migration, no new permission.

## Anti-goals

- The map and the one-bin dialog disagreeing about the same bin: both must come from the same packing code on the same
  inputs (same cartons, same trip holds, same order).
- The map telling a blind counter what they are counting (20 BR-07) — the whole warehouse on the screen counters use.
- A query count that grows with bins or cartons (the reason for the endpoint). Pinned by a test.
- Inventing cartons where data is missing (no fallback to the old grid). What cannot be drawn is counted and said.

## Constraints

- Module rules: the endpoint lives in `inventory` (`StockPackageController`, beside `/bin-packing`), reads bins through
  `warehouse :: api` only. `ModularityTest` / `ArchitectureTest` must stay green.
- Permission `inventory-stock-packages:READ` (same as `/bin-packing`), `WarehouseScope.requireWarehouse(warehouseId)`
  → 403 `OUT_OF_DATA_SCOPE` outside scope. Add both endpoints to `PermissionMatrixTest`.
- FE rules: zod parse at the API boundary, query key factory, mock adapter route for `NEXT_PUBLIC_USE_MOCK=true`,
  no component imports mock data, no bare hex (colours from `ScenePalette`), `useReducedMotion` untouched.

## Approaches

- **A — chosen: one endpoint for the whole warehouse** (+ one per shelf, owner's addition). One request, the whole map
  real. Cost: a larger response for a big warehouse (thousands of cartons, a few hundred KB) and the packer's CPU for
  every bin per request (milliseconds per bin, 2026-12-04 target).
- B — rejected: per shelf only, overview showing counts / fill %. Light, but the overview would stay not-real — against
  the request.
- C — rejected: load shelves lazily as the camera approaches. Much more complex; only worth it for a very large
  warehouse, which the project does not have.

## Design — backend (`inventory`)

### Service: `BinPackingService.ofBins`

Today `ofBin` reads per bin: `occupancy.cartonsIn(List.of(code))`, `occupancy.loadsOf(ids)`, and
`inputs.heldByTrips(warehouseId, null)` filtered to the bin. All three already accept many bins / the whole warehouse.

New public methods, `@Transactional(readOnly = true)`:

```
List<BinPackingView> ofWarehouse(UUID warehouseId)
List<BinPackingView> ofShelf(UUID warehouseId, String shelfCode)
```

both → private `ofBins(UUID warehouseId, List<StorageLocationView> bins)`:

1. `occupancy.cartonsIn(allCodes)` — one statement; group by `locationCode`.
2. `occupancy.loadsOf(allCartonIds)` — one statement.
3. `inputs.heldByTrips(warehouseId, null)` — group by `locationCode`, keep `carton() != null`. **Today this is not one
   read**: it calls `warehouses.findLocation(hold.locationId())` once per distinct held location (memoised), so its
   statement count grows with the bins that trips hold. Change it to one batched location lookup (`findLocations` by id,
   added to `warehouse :: api` if missing). Behaviour-preserving, so `ofTask` and the putaway ranker, which share it, get
   the same answers — *builder's call, recorded here*; the non-goal below is about behaviour, not this read.
4. `blindCounts.hiddenFromCaller(allCartonIds)` (`inventory :: api` `BlindCountQueries`, one statement; empty for a
   caller who may decide counts). A bin holding any hidden carton is returned with `countHidden = true`, **nothing in
   `placed` or `left`**, and no `fillPercent` — leaving out only the hidden cartons would still leak the count by
   difference. Trip holds in that bin are also left out.
5. For each bin, in location-code order: build the same `Drawn` list `ofBin` builds (standing, then reserved) and call
   the existing `view(bin, cartons, null)`.

`ofBin` is refactored to go through the same per-bin assembly (step 4) so the two cannot drift (anti-goal 1). The
order of cartons handed to the packer must be the one `ofBin` uses today — the packer is deterministic on its input
order.

Bins: the warehouse's bins with their `binSize` come from `warehouse :: api`. If `WarehouseService` has no method for
"the BIN locations of a warehouse (with size)" and "… of one shelf", add them there (one statement each; the shelf one
keyed by the shelf's code within the warehouse). Only ACTIVE / usable state is not filtered: a BLOCKED bin still holds
cartons and is drawn. INACTIVE locations (taken off the layout) are excluded — the map has no place for them.

Bins with no carton and no trip hold are **omitted** from the warehouse response (the map draws nothing there anyway)
and **included** in the shelf response (the focus card lists every bin of the shelf).

### Endpoints (`StockPackageController`)

```
GET /api/v1/inventory/stock-packages/bin-packing/warehouse?warehouseId={uuid}
GET /api/v1/inventory/stock-packages/bin-packing/shelf?warehouseId={uuid}&shelfCode={code}
```

- `@RequiresPermission(inventory-stock-packages:READ)`, public handler (see CLAUDE.md §5).
- 404 `WAREHOUSE_NOT_FOUND` / `SHELF_NOT_FOUND` (or the existing closest codes; add a code + en/vi bundle entries only if
  none fits → `MessageBundleTest`), 403 `OUT_OF_DATA_SCOPE`.
- Response: `{ "bins": [BinPackingResponse, …] }` — each element exactly today's `BinPackingResponse` (`refusal` always
  absent), mapped by the existing `StockPackageWebMapper`, plus `countHidden` (boolean, omitted when false under
  NON_NULL / always present — follow the mapper's convention). `ofBin` / `/bin-packing` is not changed (non-goal).
  Wrapped in an object so a field (e.g. a total) can be added
  later without breaking the FE.
- Not paged: the map needs all of it at once. No cap in the first version; measure on the demo seed and record the
  response size in the PR. If a real warehouse exceeds ~1 MB, revisit (a compact field set or C).

### Tests (backend)

- Unit: `ofBins` groups cartons and holds per bin; a bin's view equals `ofBin` for the same bin (same placed list).
- Integration: a bin under an open blind count → `countHidden`, empty `placed`, for a counter without
  `inventory-cycle-counts:APPROVE`; the full bin for one with it (use the existing cycle-count fixtures in `support/`).
- Integration (`support/DemoData`, Testcontainers): both endpoints return the demo warehouse's cartons; a warehouse
  outside scope → 403; unknown shelf → 404; **statement count is the same for a warehouse with 1 bin of cartons and one
  with many, with open putaway trips holding several bins** (measure as `.claude/skills/jpa-orm-review` describes).
- `PermissionMatrixTest`, `ModularityTest`, `ArchitectureTest`, `tools/verify.py`.

## Design — frontend (`features/warehouse-map`)

### Data

- `api-cartons.ts`: `getWarehousePacking(warehouseId)`, `getShelfPacking(warehouseId, shelfCode)`, parsed with
  `z.object({ bins: z.array(beBinPackingSchema) })` (reuse `lib/domain/bin-packing.ts`). Paths into `BIN_PACKING_API`.
- `queries.ts`: `useWarehousePacking(warehouseId, enabled)`, `useShelfPacking(warehouseId, shelfCode, enabled)` with
  `createQueryKeys`; enabled only with `inventory-stock-packages:READ` (`useCan`, UI-only, BE re-checks).
  Both return `Map<locationCode, BinPacking>`.
- Mock adapter: routes for both, built from the existing mock packing fixture of the one-bin dialog.

### Drawing: `packedCartonParts` (pure, `cartons-3d.ts`)

```
packedCartonParts(shelf: LayoutShelf, packing: ReadonlyMap<string, BinPacking>): CartonPart[]
```

For each bin of the shelf with a packing: each `placed` carton → a `CartonPart`:
- size `[widthMm, heightMm, lengthMm] / 1000` (already turned by the BE when `turned`);
- position: bin's local origin = its footprint's front-left corner on the level floor (`levelFloorY`, + pallet height for
  a PALLET bin, as today), then `+ xMm` along the shelf, `+ yMm` into the depth (away from the pick face), `+ zMm` up;
  converted to world with the existing `shelfFrame(shelf).toWorld` and `yaw` so the label face (+z local) points to the
  aisle — the same orientation rules `cartonParts` uses today;
- `lpn`, plus `sku` and `kind` (new optional fields on `CartonPart`).

The BE packs in the bin's real inside (`widthM × lengthM`); the map draws the bin from its layout footprint. They come
from the same bin, but if they differ the cartons are drawn at true size anchored at the front-left corner (no
scaling — real size is the point). The builder verifies the axis mapping against the one-bin dialog
(`bin-scene.ts`, which already maps BE mm to three.js) and reuses its convention.

`cartonParts` (the fake grid), `WAREHOUSE_MAP_3D.cartonUnits` and the per-bin `useBinCartons` are removed once nothing
uses them (check `LocationBay` / `LocationCartons` first; the location detail page keeps its own list query).

### Rendering

- **Overview** (no shelf focused): `useWarehousePacking`; `Cartons3D` draws `STANDING` cartons as plain boxes (the
  `plain` material, no LPN atlas) — cheap for thousands of instances. `RESERVED` (places putaway trips hold) not drawn.
- **Shelf focused**: `useShelfPacking`; textured cartons with the real LPN label (existing `LpnLabels3D`, its
  `LPN_LABEL_MAX` atlas limit unchanged); `RESERVED` drawn as a translucent box so people see the room already promised.
- Loading: draw the shelves without cartons; no skeleton boxes. Error: a line in the focus card ("Không đọc được thùng"),
  map still usable. No permission: no cartons, no request.
- Not drawable / left over: a bin with `drawable = false` (no size) or cartons in `left` (`NO_SPACE`, `UNMEASURED`) draws
  only what was placed; the focus card says "N thùng không vẽ được" with the reason. Nothing invented.
- Counted bin (`countHidden`): no boxes; the focus card says "Đang kiểm kê — không hiện thùng" and, in the shelf view,
  the bin outline is marked. No fallback count (today's `ceil(capacity/2)` guess goes with `cartonParts`).
- Legend / note on the map: "Vị trí thùng trong ô là cách xếp tham khảo; số thùng, mã LPN và kích thước là thật."
  Text into `constants/labels-*.ts`.

### Tests (frontend)

- `packedCartonParts`: a carton at (0,0,0) lands at the bin's front-left floor corner; x/y/z offsets move it along
  shelf / depth / up; a `countHidden` bin → no parts; a rotated shelf (theta ≠ 0) and a north-facing shelf keep the label face to the aisle; PALLET bin
  adds pallet height; non-drawable bin → no parts.
- Contract: zod parses a captured BE fixture of each endpoint; mock-contract test for the adapter routes.
- `Cartons3D` / scene: overview makes one packing request (not one per bin); focusing a shelf makes one shelf request;
  no request without the permission.
- `vitest` on the feature, `eslint` on changed files, `pnpm run typecheck`; full `pnpm run validate` before the PR.

## Left to the builder

- Exact error codes for an unknown warehouse / shelf (reuse before adding).
- Whether `warehouse :: api` needs the two new bin-listing methods or already has an equivalent.
- Response size measured on the demo seed, reported in the PR.
- Overview box colour (kraft from `ScenePalette`, or a per-SKU tone from existing palette tokens) — kraft by default.

## Business docs

No business rule changes: the map stays "visual only" (06 BR-05). If the team wants it written down, a one-line note in
kltn-docs 06 §4.4 that the 3D map draws real cartons in a reference arrangement — to be proposed to the owner (docs
Rule 2), not done here.
