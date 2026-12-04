# Trial packing of a bin, and its 3D view — design

Owner decision 2026-12-04 (this conversation): a bin takes a carton only when the cartons **can actually be arranged**
in it, not when their summed volume is below the bin's; the arrangement found is also what a read-only 3D view of the
bin draws. Approach A (a small packer of our own) chosen over reusing the vehicle load planner.

## Intent

Today `PutawayRanker` accepts a bin while `Σ carton volume ≤ bin volume` (05 BR-03, 06 BR-19), with no fill factor
(`warehouse.utilization_factor` applies only to the capacity board, C43). Ten cartons of 0.1 m³ "fit" a 1 m³ bin even
when only six can stand in it, so the clerk walks to a bin the goods do not go into. The owner wants the system to say
only what is physically true, and to **show** it: people see in 3D where the cartons stand and that the new one goes in.

## Goals

1. A pure packer that answers "can these cartons stand in this bin" and, when yes, where each one stands.
2. The putaway room rule becomes the packer's answer (suggestions, a bin chosen by hand, confirmation, trips, and the
   move suggestions that judge room by putaway's rule).
3. Two read-only endpoints returning a bin's arrangement: as it stands now, and with a putaway task's carton added.
4. FE: a "Xem 3D" view (a) on each bin suggested for a putaway task, (b) on a bin's location detail page.
5. The business rule recorded in kltn-docs (05 BR-03, 06 BR-19, 06 §4.4) — proposal to the owner first (docs Rule 2).

## Non-goals

- Positions are **not stored** and not imposed on the worker. Every read packs again from what stands in the bin.
  The arrangement proves that one exists; the worker may arrange it otherwise.
- No change to a move by hand, a put-back, or the size rule (`CartonFit`, `tg_stock_package_fits_bin`): C24 stays.
- No change to the weight rule, to the ranking order (groups SAME_LOT / EMPTY / SAME_SKU / OTHER_SKU), or to the
  capacity board.
- No migration. The packer cannot be stated as a CHECK; the database keeps stating the size rule only (an accepted
  exception to "every invariant twice", written in the packer's javadoc).

## Anti-goals

- The 3D view and the accept/refuse decision disagreeing. They must be the same call on the same inputs.
- A packer slow enough that ranking a warehouse's bins becomes noticeable (target: all candidates of a warehouse in
  well under 100 ms of CPU for typical bins of ≤ 50 cartons).
- A non-deterministic answer (same inputs → same arrangement, every time; no randomness, no time budget).

## Approaches

- **A — chosen: a small deterministic packer in `inventory/internal/domain`.** Milliseconds per bin, so it can run for
  every candidate. Heuristic: it may say "no" where a cleverer hand would fit the carton. Safe, not optimal.
- B — rejected: reuse the vehicle planner (`fulfillment/.../loadplanning`, ~5,000 lines, 4–10 s per search). It lives
  in another module's `internal`, and seconds per bin cannot rank hundreds of bins.
- C — rejected: store each carton's position at putaway. Forces the worker to a coordinate, leaves holes on picking,
  and diverges from the shelf the moment someone shifts a carton.

## Design — backend (`inventory`)

### The packer: `BinPacking` (pure, `inventory/internal/domain`)

Input: the bin's inside (`CartonFit.Space`, metres; width × length × clear height) and a list of cartons, each
`(ref, CartonFit.Carton, fixed order key)`. Output: `Packing(fits, placed[(ref, x, y, z, l, w, h, turned)], left[(ref,
reason)])` in millimetres, origin at the bin's front-left-floor corner.

Rules (all from what exists today):
- A carton stands upright, never on its side (`CartonFit`); it may be turned on the horizontal only when `rotatable`.
- A carton with no full size (`!measured()`) is not placed and does not block: listed in `left` with reason
  `UNMEASURED`, `fits` unaffected — today it takes zero volume ("what is not known is not checked").
- A bin without clear height (legacy level): height unlimited for the packer as for `CartonFit`.
- Stacking: a carton may stand on others only where its base is supported (see "Left to decide" 2).
- Clearance: a carton must leave the configured gap to walls and neighbours (see "Left to decide" 1).

Algorithm (builder's choice within these bounds): extreme-point placement, cartons sorted by footprint area desc,
height desc, then the order key (LPN) — deterministic. Cartons already in the bin and new ones are packed **together**
in that one order (packing the standing ones first can fail where packing all together succeeds, and positions are not
stored, so the standing ones need not keep a place); `fits` = every measured carton placed.

### Where the rule changes

- `PutawayRanker.refusal` / `rank`: `NO_ROOM` when the packing of (standing + reserved by trips + the new group) does
  not fit; replaces the free-volume comparison. `freeVolumeM3` stays in the suggestion as information and as the
  best-fit tie-break. Weight check unchanged.
- To pack, the ranker needs cartons, not sums: `BinOccupancyQuery.cartonsIn(codes)` already returns each carton's
  size and rotation; `Occupancy` (or a new input beside it) carries the bin's carton list; `BinSuggestionInputs.Reserved`
  carries the reserved carton's size. One statement per kind of fact, as today (no per-bin query).
- Callers that change behaviour through this: `PutawayService.suggest`, the hand-chosen bin check and confirmation
  (under the existing bin advisory lock), `PutawayTripService` planning, `MoveSuggestionService`.
- Existing bins already over-packed by the volume rule: their standing cartons may not all pack. Then the bin takes
  nothing more, and the 3D shows the cartons that could not be drawn as a list (`left`, reason `NO_SPACE`).

### Endpoints (read-only)

- `GET /api/v1/inventory/bins/{locationCode}/packing` — the bin as it stands (+ trip reservations, marked).
  Permission: the one the location detail page reads with (builder: reuse, do not invent a new resource).
- `GET /api/v1/putaway-tasks/{taskId}/suggestions/{locationCode}/packing` — the same plus the task's carton, marked
  `incoming`. `PUTAWAY_TASKS:READ`, scope WAREHOUSE.
- Response: `{ locationCode, bin: {widthMm, lengthMm, heightMm|null}, fits, fillPercent, placed: [{lpn, sku,
  xMm, yMm, zMm, lengthMm, widthMm, heightMm, turned, kind: STANDING|RESERVED|INCOMING}], left: [{lpn, sku, reason}] }`.
  The suggestion endpoint must use the exact inputs the ranker used (same reads), so the picture matches the
  suggestion.
- Tests: packer unit tests (deterministic, rotation, no lying down, unmeasured, legacy height, a "volume fits but
  packing does not" case), `PutawayRanker` tests updated, an integration test of putaway refusing such a bin,
  `PermissionMatrixTest`, `ModularityTest`/`ArchitectureTest` run.

## Design — frontend

- A business-free 3D component `BinViewer3D` (`components/backoffice/`), lazy-loaded with `next/dynamic`: the bin's
  frame, cartons as boxes coloured by kind (standing neutral, reserved hatched/transparent, incoming highlighted),
  LPN labels, camera presets, light/dark via tokens. Reuse the load-planning viewer's pieces by moving the generic
  ones (camera presets, view buttons, scene theme, box mesh) to a shared place — features may not import each other.
- Putaway: a "Xem 3D" action per row of the suggested bins (`SlottingSuggestionList` gets an optional row action) →
  dialog with the viewer + fit verdict + `left` list.
- Location detail (`warehouse-map/.../locations/detail`), BIN locations only: a "Xem 3D" button → same dialog,
  current contents.
- Each feature: `api.ts` + zod DTO + query key; the dialog states (loading skeleton, error, empty bin).
- Caption under the view: the arrangement is one way the cartons fit, computed by the system; the shelf may be
  arranged differently.

## Documentation

kltn-docs: proposal to the owner before editing — 05 BR-03, 06 BR-19, 06 §4.4 step 3 ("free volume" → "trial
packing fits"), the 3D view in 05 §4.3 and 06; glossary entry "Xếp thử (trial packing)". CLAUDE.md §4 Putaway
paragraph updated with the rule.

## Calls made by the designer (check these)

- **Bin resize guard (06 BR-23, `BinStranding`) switches to packing too**: a new bin size or carton-unit size is
  refused when the cartons standing in a bin would no longer pack. Otherwise the map could approve a resize that
  leaves a bin in the state this rule refuses. Changes that guard's refusals and tests.
- **`takesTheLot` (ranking of empty bins by the rest of the lot) stays on volume.** It orders, it does not accept:
  acceptance is the packer's answer for the carton(s) actually being put away. Packing the whole lot per empty bin
  would cost a second, larger packing per candidate for an ordering hint.
- **The task packing endpoint answers for any BIN of the task's warehouse**, suggested or not, so "why not" can be
  shown (`fits=false`, the incoming carton in `left`). A location of another warehouse → 404/403 as the location reads.
  The FE shows "Xem 3D" only in the two agreed places.
- **A bin with no width or no length** is unlimited on that side, as in `CartonFit`; the packer cannot draw it, so the
  endpoint answers `fits=true`, `placed=[]`, `drawable=false` and the FE says the bin's size is not declared.
- **"Standing" = IN_STOCK cartons in the bin**, the same set occupancy reads today (plus trip reservations). RECEIVING
  cartons are labelled in receiving areas, not in putaway bins.

## Decided by the owner (2026-12-04)

1. **Clearance 10 mm** between cartons and to the bin's walls (not to the clear height above), configurable:
   `stockflow.inventory.bin-packing.clearance-mm` (default 10). The same value for the ranker and the 3D view.
2. **Stacking support 100%**: a carton stands on the floor or wholly on the top faces of cartons below, at one height.
3. **Stacking on another SKU is allowed.**

## Left to the builder

The exact extreme-point variant; class and DTO names; how `Occupancy` carries the carton list; FE file placement
within the rules; label texts (in `constants/`).
