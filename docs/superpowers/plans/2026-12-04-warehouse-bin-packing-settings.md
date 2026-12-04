# Per-warehouse Bin Packing Settings Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Each warehouse's manager sets the bin packing clearance (0-50 mm) and the utilization factor (70-100%), and putaway judges a bin's room by both.

**Architecture:** Two columns on `warehouse.warehouse` (the factor exists; `bin_clearance_mm` is new), read by inventory through
`warehouse :: api` as `BinPackingSettings`. `PutawayRanker` takes a `Rule` (packer + factor) instead of a bare
`BinPacker`, and says why it refuses (`Cause`). The FE factor dialog of the capacity board edits both.

**Tech Stack:** Spring Boot / Spring Modulith / Flyway / JUnit (BE); Next.js / zod / react-hook-form / Vitest (FE).

**Spec:** `docs/superpowers/specs/2026-12-04-warehouse-bin-packing-settings-design.md`

## Global Constraints

- Utilization factor range **[0.70, 1]**, four decimals (`numeric(5,4)`); clearance **0-50 mm**, integer, default **10**.
- Existing factors below 0.70 are raised to 0.70 by the migration.
- A bin takes cartons when: size fits; packing with the warehouse's clearance places all; summed volume after putaway
  <= factor x bin volume (skipped when the bin has no volume); weight within limit.
- Lowering the factor / raising the clearance is never refused. BR-23 (bin resize) judges packing with the warehouse's
  clearance only, never the factor.
- `UpdateWarehouseRequest.binClearanceMm` optional; absent keeps the current one (as the factor).
- No new permission; no env var any more (`stockflow.inventory.bin-packing.clearance-mm` removed).
- Migration version above every merged one: `V20270316000100__warehouse_bin_packing_settings.sql`.
- Commit messages without tool attribution (BE skill git-commits; FE author HoaiPhuongcoder, no trailers).
- Branch `claude/festive-ride-vbumo5` in BE, FE, docs.

## Review Focus

1. A bin with no clear height (volume null) must not be refused by the fill limit - test in Task 2.
2. A group move (several cartons) sums the group's volume against the limit, not one carton's - test in Task 2.
3. Inventory tests mocking `WarehouseService` get `Optional.empty()` for settings: defaults (10 mm, factor 1) apply,
   never an NPE - `BinSuggestionInputs.ruleOf` test in Task 2.
4. FE: a factor of 69.99% or a clearance of 51 / 10.5 mm is refused inline before submit - test in Task 3.
5. `freeVolumeM3` of a suggestion never negative when a bin already exceeds the limit - test in Task 2.

---

### Task 1: Warehouse stores and serves the two settings (BE `warehouse`)

**Files:**
- Create: `src/main/resources/db/migration/V20270316000100__warehouse_bin_packing_settings.sql`
- Create: `src/main/java/com/stockflow/warehouse/api/BinPackingSettings.java`
- Create: `tools/db/qa/99_warehouse_bin_packing_settings.sql`
- Modify: `warehouse/internal/domain/Warehouse.java`, `entity/WarehouseJpaEntity.java`,
  `repository/WarehousePersistenceMapper.java`, `service/UpdateWarehouseCommand.java`,
  `service/WarehouseLayoutServiceImpl.java`, `service/WarehouseSummary.java`, `controller/dto/UpdateWarehouseRequest.java`,
  `controller/dto/WarehouseResponse.java` (+ its mapping), `api/WarehouseService.java`, `service/WarehouseServiceImpl.java`
- Test: `WarehouseTest`, `WarehouseControllerHttpTest`, `WarehouseLayoutServiceIntegrationTest`

**Interfaces:**
- Produces: `record BinPackingSettings(BigDecimal utilizationFactor, int clearanceMm)` with
  `static final BinPackingSettings DEFAULT = (1, 10)`; `Optional<BinPackingSettings> WarehouseService.binPackingSettings(UUID warehouseId)`.
- Produces: `Warehouse.changeBinClearance(int mm)`, `Warehouse.binClearanceMm()`; `Warehouse.MIN_UTILIZATION_FACTOR = 0.7`.
- Produces: JSON `binClearanceMm` on `UpdateWarehouseRequest` (optional, `@Min(0) @Max(50)`) and `WarehouseResponse`.

- [ ] Step 1: Tests first. `WarehouseTest.utilizationFactor`: `0.6999` and `0.5` now refused (VALIDATION_FAILED), `0.7` accepted.
  New `binClearance`: default 10; 0 and 50 accepted; -1, 51 refused; a refused value changes nothing.
  `WarehouseControllerHttpTest`: PUT with `binClearanceMm: 25` answers it back; with `binClearanceMm: 51` → 400;
  without it keeps the current one.
- [ ] Step 2: Run `mvn test -Dtest='WarehouseTest,WarehouseControllerHttpTest' -Dsurefire.failIfNoSpecifiedTests=false` → FAIL (compile).
- [ ] Step 3: Migration: `UPDATE warehouse.warehouse SET utilization_factor = 0.7 WHERE utilization_factor < 0.7`;
  drop and re-add `ck_warehouse_utilization_factor` as `>= 0.7 AND <= 1`; add
  `bin_clearance_mm smallint NOT NULL DEFAULT 10` with `ck_warehouse_bin_clearance_mm CHECK (bin_clearance_mm BETWEEN 0 AND 50)`;
  update the factor column comment (now also the putaway fill limit). Domain, entity, mapper, command, service, DTOs,
  api as in Interfaces. Javadoc of `Warehouse` and the migration header say why (owner decision 2026-12-04, C43 re-decided).
- [ ] Step 4: QA SQL: an update to factor 0.69 and to clearance 51 / -1 are refused by the checks.
- [ ] Step 5: Run Step 2's tests + `WarehouseLayoutServiceIntegrationTest,RepositorySqlQaTest,ModularityTest,ArchitectureTest` → PASS; `tools/verify.py` clean (except the known Flyway-order note from develop).
- [ ] Step 6: Commit `feat(warehouse): store each warehouse's bin clearance and keep its factor at 70% or more`.

### Task 2: Putaway judges room by the warehouse's settings (BE `inventory`)

**Files:**
- Modify: `inventory/internal/domain/PutawayRanker.java`, `service/BinSuggestionInputs.java`, `service/PutawayService.java`,
  `service/MoveSuggestionService.java`, `service/PutawayTripService.java` (if it ranks), `service/BinStranding.java`,
  `service/BinPackingService.java`, `controller/dto/BinPackingResponse.java`, `controller/StockPackageWebMapper.java`,
  `application.yml` (remove the bin-packing block)
- Delete: `service/BinPackingConfig.java`, `BinPackingConfigTest.java`
- Test: `PutawayRankerTest`, `BinSuggestionInputsTest`, `BinPackingHttpTest`, `PutawayServiceConfirmTest`, `BinResizeStrandingIntegrationTest`

**Interfaces:**
- Consumes: Task 1's `WarehouseService.binPackingSettings`.
- Produces: `record PutawayRanker.Rule(BinPacker packer, BigDecimal utilizationFactor)` with `static Rule of(BinPackingSettings)`;
  every `rank / fits / refusal` takes `Rule` where it took `BinPacker`.
- Produces: `enum PutawayRanker.Cause { SIZE, PACKING, FILL_LIMIT, WEIGHT }`; `static Cause cause(Rule, List<Need>, Bin, Occupancy)`;
  `refusal` = `SIZE → DOES_NOT_FIT`, other causes → `NO_ROOM`, null → null.
- Produces: `BinSuggestionInputs.ruleOf(UUID warehouseId)` (empty settings → `BinPackingSettings.DEFAULT`).
- Produces: `BinPackingView` / `BinPackingResponse` gain `int clearanceMm`, `BigDecimal fillLimitPercent` (factor x 100,
  null when the bin has no volume), `String refusalCause` (Cause name or null).

- [ ] Step 1: Tests first, in `PutawayRankerTest` (constant `RULE = new Rule(new BinPacker(10), BigDecimal.ONE)` replaces `PACKER`):
  - `fillLimitRefusesWhatThePackingWouldTake`: bin 1 m³ that packs the carton, factor 0.85, occupied 0.80 m³, carton 0.06 m³ → cause `FILL_LIMIT`, refusal `NO_ROOM`.
  - same with factor 1 → null.
  - `noVolumeNoFillLimit`: bin with `capacityM3 == null` and factor 0.7 → not refused by the limit.
  - `groupSumsAgainstTheLimit`: two cartons of 0.06 m³ into 0.80/1 m³ at 0.9 → FILL_LIMIT; one carton → null.
  - `freeVolumeIsWhatTheLimitLeaves`: suggestion's `freeVolumeM3` = factor x capacity - occupied, 0 when below 0.
  - `clearanceIsTheWarehouses`: a carton 0.48 m wide in a 0.5 m bin packs with clearance 10, not with 20 → PACKING.
  `BinSuggestionInputsTest.ruleOfDefaultsWhenTheWarehouseSaysNothing`: mocked `binPackingSettings` → `Optional.empty()` gives clearance 10, factor 1.
  `BinPackingHttpTest`: after setting the demo warehouse's factor to 0.7 and clearance to 20 (SQL), the bin view answers
  `clearanceMm: 20`, `fillLimitPercent: 70`; a task view refused by the limit answers `refusalCause: FILL_LIMIT`.
- [ ] Step 2: Run `mvn test -Dtest='PutawayRankerTest,BinSuggestionInputsTest,BinPackingHttpTest' -Dsurefire.failIfNoSpecifiedTests=false` → FAIL.
- [ ] Step 3: Implement. Order in `cause`: SIZE, PACKING (`rule.packer().fits(...)`), FILL_LIMIT
  (`bin.capacityM3() != null && occupancy.volumeM3() + Lot.of(needs).volumeM3() > capacityM3 x factor`), WEIGHT.
  Every service resolves the rule of the bin's warehouse once per call (`inputs.ruleOf(warehouseId)`); `BinStranding`
  builds the packer from the bins' warehouse settings (by `StorageLocationView.warehouseId()`), factor unused.
  `PutawayService.confirm` message for FILL_LIMIT: "%s is filled to the warehouse's limit". Update javadoc that
  claimed a single clearance or "capacity board only".
- [ ] Step 4: Run Step 2's tests + `PutawayServiceConfirmTest,BinResizeStrandingIntegrationTest,Putaway*IntegrationTest,MoveSuggestion*Test,PermissionMatrixTest,ModularityTest,ArchitectureTest` → PASS; `verify.py`.
- [ ] Step 5: CLAUDE.md §4 Putaway paragraph: clearance and fill limit per warehouse. Commit
  `feat(inventory): judge a bin's room by its warehouse's clearance and fill limit`.

### Task 3: FE — edit the settings, show them in the 3D view

**Files:**
- Modify: `src/features/warehouse-capacity/{schemas,types,api,mutations}.ts`, `components/detail/FactorDialog.tsx`
  (+ test), `src/constants/numbers.ts` (factor min 70, clearance 0-50), `src/constants/labels-*.ts` for the dialog;
  `src/lib/domain/bin-packing.ts`, `src/constants/bin-packing.ts` (drop `clearanceMm`), `components/backoffice/bin-viewer/BinPackingBody.tsx`
  (+ test), mock routes for warehouse update and bin packing.

**Interfaces:**
- Consumes: BE JSON `binClearanceMm` (warehouse), `clearanceMm`, `fillLimitPercent`, `refusalCause` (bin packing).
- Produces: `utilizationFactorInput` becomes `{ factorPercent, binClearanceMm }`; mutation `useUpdateUtilizationFactor` sends both.

- [ ] Step 1: Tests first: FactorDialog refuses 69.99 % and clearance 51 / 10.5 / -1 inline (submit disabled), sends
  `{ utilizationFactor: 0.85, binClearanceMm: 15 }` for 85 / 15; BinPackingBody shows "Khe hở 20 mm", "Tối đa 70% (hệ số
  sử dụng của kho)" and the cause text for `FILL_LIMIT` ("Vượt hệ số sử dụng của kho").
- [ ] Step 2: `npx vitest run src/features/warehouse-capacity src/components/backoffice/bin-viewer src/lib/domain` → FAIL.
- [ ] Step 3: Implement; dialog title "Thiết lập xếp hàng vào bin"; BR comments cite 06 §4.6 / C43 (2026-12-04).
- [ ] Step 4: Step 2's command → PASS; `pnpm run validate` → exit 0.
- [ ] Step 5: Commit `feat(warehouse-capacity, bin-viewer): edit the bin clearance and show the fill limit`.

### Task 4: Docs (kltn-docs)

**Files:** `docs/open-questions/README.md` (C43), `docs/warehouse/05-putaway/README.md` (§4.2, BR-03),
`docs/warehouse/06-warehouse-map-slotting/README.md` (§4.4 step 2, §4.6 step 2, BR-19, BR-20), glossary if it defines the factor.

- [ ] Step 1: C43 re-decided 2026-12-04: the factor also limits putaway, range [70%, 100%]; clearance per warehouse 0-50 mm, default 10.
- [ ] Step 2: 05 / 06 rules state the four checks in order; remove "capacity board only".
- [ ] Step 3: Grep `hệ số sử dụng`, `10 mm`, `(0%, 100%]` across `docs/` and align. Commit `docs(05, 06): per-warehouse fill limit and clearance`.

### Task 5: Push and update the PRs

- [ ] Push all three repos (BE needs the owner's go-ahead, already given for this branch's work); update the three PR
  descriptions with the new settings; final whole-branch review.
