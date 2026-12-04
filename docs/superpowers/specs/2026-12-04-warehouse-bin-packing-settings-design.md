# Per-warehouse bin packing settings — design

Date: 2026-12-04. Owner decisions in this conversation; follows `2026-12-04-bin-trial-packing-3d-design.md`.

## Why

The trial packing (BinPacker) decides whether a bin has room, with one clearance for the whole system (an environment
variable, 10 mm). The owner wants each warehouse's manager to tune how full a bin may get, from the screen, without a
redeploy: some warehouses need working room left in a bin, others pack tight.

## Decisions (owner, 2026-12-04)

1. **Per warehouse**, not system-wide.
2. **The fill limit is the existing utilization factor** (`warehouse.warehouse.utilization_factor`, 06 §4.6, C43), no
   second percentage. It now also limits putaway, which reverses C43's "capacity board only".
3. **The factor may not go below 70%**: allowed range becomes [70%, 100%] (was (0%, 100%]).
4. **The clearance is per warehouse too**, edited beside the factor.
5. **Approach A**: two columns on `warehouse.warehouse`, edited where the factor is edited today; no new screen, no
   separate change history (the warehouse update is already audited).

## Approaches considered

- **A (chosen):** a `bin_clearance_mm` column beside `utilization_factor`; both edited in the capacity board's factor
  dialog (FE `warehouse-capacity/FactorDialog`, which sends `PUT /warehouses/{id}` with `utilizationFactor`). Least work;
  the audit of the warehouse update records who changed what.
- **B:** a separate "packing settings" screen per warehouse with its own change log (like the freight budget setting).
  Clearer trail, about twice the work, and the factor would have to move off the capacity board.
- **C:** one system-wide admin setting. Ruled out by decision 1.

## The rule after the change (05 BR-03, 06 BR-19 / BR-20)

A bin takes cartons when, in this order:

1. each carton fits the bin dimension by dimension (unchanged, `CartonFit`);
2. a trial packing with **the warehouse's clearance** places everything (unchanged rule, clearance now per warehouse);
3. **new:** the cartons' summed volume after the putaway ≤ **factor × the bin's computed volume** - what stands there,
   what trips hold, and the new cartons; skipped for a bin without a computed volume (level without a clear height);
4. the load stays within the weight limit (unchanged).

Steps 2-4 all answer `NO_ROOM` as today. The 3D view says which one refused (packing or fill limit), so the clerk can
tell "no place for it" from "over the warehouse's limit".

## Behaviour around the edges (my calls, owner may correct)

- **Clearance range: 0-50 mm, default 10.** Integer millimetres. The environment variable
  `BIN_PACKING_CLEARANCE_MM` / `stockflow.inventory.bin-packing.clearance-mm` is removed; the column default is 10.
- **Existing factors below 0.70 are raised to 0.70** by the migration (demo data only, QD-1), then the CHECK becomes
  `utilization_factor >= 0.7 AND <= 1`.
- **Lowering the factor or raising the clearance is never refused** because bins already exceed the new limit: those
  bins only stop taking more; nothing standing is moved. BR-23 (resizing a bin) keeps judging by packing with the
  warehouse's clearance, and only when the resize makes the bin worse (as fixed in review of PR #626) - the factor
  plays no part in BR-23: it is a "how full we want it", not "the goods no longer stand".
- **Free volume shown and ranked** (`freeVolumeM3` of a suggestion) becomes factor × volume - occupied, so the
  suggestion list and the refusal agree; may be negative-clamped to 0 for display.
- **Capacity board** keeps using the factor as today; its meaning is now also the putaway limit, so the dialog's help
  text says so.
- **Manual move / move suggestions** (`MoveSuggestionService`) follow the same rule as putaway (they share
  `PutawayRanker.refusal`). The manual move itself still checks size only (11 BR-10, C24), unchanged.
- **Who edits:** whoever may update the warehouse today (`warehouse-warehouses:UPDATE`, warehouse scope); no new
  permission.

## Where it lands in the code (for the builder)

BE:
- Migration (version above every merged one, e.g. `V20270316000100__warehouse_bin_packing_settings.sql`): raise
  factors < 0.7, replace `ck_warehouse_utilization_factor`, add `bin_clearance_mm smallint NOT NULL DEFAULT 10` with
  `CHECK (bin_clearance_mm BETWEEN 0 AND 50)`. Adversarial SQL under `tools/db/qa/`.
- `warehouse`: `Warehouse` aggregate (bounds stated twice), entity, mapper, `UpdateWarehouseRequest`
  (`binClearanceMm` optional, absent keeps the current, like the factor), `WarehouseSummary` / responses, and the
  `warehouse :: api` view the inventory module reads: `PutawayCandidate` (or a small `BinPackingSettings` view of the
  warehouse) carries the factor and the clearance.
- `inventory`: `BinPackingConfig` singleton goes; `BinPacker` is built per warehouse (cheap record). `PutawayRanker.Bin`
  gains the fill limit (factor × capacity); `refusal` adds step 3. `BinSuggestionInputs`, `PutawayService`,
  `MoveSuggestionService`, `BinStranding`, `BinPackingService` take the packer of the bin's warehouse.
- `BinPackingResponse`: `clearanceMm`, `utilizationFactor`, `fillLimitPercent`, and the refusal cause
  (`PACKING` / `FILL_LIMIT` / `WEIGHT` / `SIZE`) for the 3D view.

FE:
- `warehouse-capacity` FactorDialog becomes "Thiết lập xếp hàng vào bin": factor % (min 70) and clearance mm (0-50),
  zod bounds citing 06 §4.6; schema / api / mock updated.
- Bin 3D view shows "Đã lấp x% / tối đa y% (hệ số sử dụng của kho)" and the clearance from the response, dropping
  the hard-coded `BIN_PACKING_LIMITS.clearanceMm`; the "Không lọt" reason names the cause.

Docs (kltn-docs): C43 re-decided; 05 BR-03 and §4.2; 06 §4.4 step 2, §4.6 step 2, BR-19, BR-20; glossary "Hệ số sử
dụng" if present.

## Non-goals

- No change history beyond the existing audit of the warehouse update.
- No per-zone or per-bin settings.
- No change to the packing heuristic itself.
