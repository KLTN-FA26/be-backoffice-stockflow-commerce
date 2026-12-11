package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Load plans of full-truckload shipping (SCRUM-287 PR D; kltn-docs 09 §4.2, §5, BR-09..BR-15). Every call is limited to
 * the caller's warehouses. Every change names the plan version it was decided on ({@code expectedVersion}); another
 * version is 409 {@code OPTIMISTIC_LOCK}.
 */
public interface LoadPlans {

    // ---- views -----------------------------------------------------------------------------------------------------

    /**
     * A parcel as planning shows it: sizes in whole mm (measured cm rounded up), its place ({@code vehicleSeq}) or why
     * it has none ({@code unplacedReason}). {@code partName} is its SKU, {@code orderLineId} the order line it holds
     * (null when it holds none or several): the line the dispatcher ticks as filler cargo (RTM-LPGROUP). {@code fill}:
     * filler cargo of a PRIORITY_FILL plan. {@code productName}: what the SKU(s) of {@code partName} are called (the
     * variant name, joined by " + " as the SKUs are); null when the parcel holds no order line or a name is unknown.
     * {@code lpn}: the carton's LPN (kltn-docs 08 BR-02), the code the screens and the loading sheet show first;
     * {@code labelCode} stays as the small secondary code (null if none).
     */
    record ParcelView(UUID packageId, String labelCode, UUID shipmentId, String shipmentCode, String partName,
                      int lengthMm, int widthMm, int heightMm, BigDecimal weightKg, boolean rotatable,
                      Integer vehicleSeq, String unplacedReason, UUID orderLineId, boolean fill,
                      String productName, String lpn) { }

    /**
     * A full-truckload shipment waiting for dispatch with the parcels no live plan holds (LP-5: chosen whole).
     * {@code packagesInOtherPlans} counts its parcels another plan holds (only after a plan left some behind).
     * {@code sourceType} is always ORDER: transfers between warehouses were removed. {@code customerName} is the
     * customer's registered name and {@code deliveryProvinceName} the province of the order's delivery address, so a
     * dispatcher tells the shipments apart without opening each order; both are what the delivery note of the same
     * shipment already shows, and null when the order or its address is not known. {@code ridesWithShipmentIds} (WF-05
     * redelivery review round 2 N2): the shipments this one must leave with - returned goods riding with the next batch
     * and that batch's own shipments - in the same plan, a rider on a vehicle carrying the batch; empty when none.
     * {@code customerId}, {@code deliveryKey} and {@code deliveryAddressLine} (VC-13, HOP-DONG-API §1.11, F11): whose
     * goods and to which address; with consolidation off a plan takes one key only, so the form greys out the other
     * keys once one is picked, comparing the very string the backend compares. Null when the order or its address is
     * not known.
     */
    record CandidateShipment(UUID shipmentId, String code, UUID orderId, String orderNumber,
                             boolean allowPartialShipment, Instant readyAt, int packageCount, int packagesInOtherPlans,
                             BigDecimal weightKg, long volumeMm3, List<ParcelView> packages, String sourceType,
                             String customerName, String deliveryProvinceName, List<UUID> ridesWithShipmentIds,
                             UUID customerId, String deliveryKey, String deliveryAddressLine) { }

    /**
     * {@code shipmentCount}: the shipments of the plan; {@code sourceType} is always ORDER. {@code warehouseCode} and
     * {@code warehouseName} name {@code warehouseId}, so the list needs neither the warehouse list nor
     * {@code warehouse-warehouses:READ}; null only if the warehouse is unknown.
     */
    record PlanRow(UUID loadPlanId, String code, UUID warehouseId, String status, String selectionMode,
                   int shipmentCount, int packageCount, int vehicleCount, int unplacedCount, Instant createdAt,
                   Instant calculatedAt, Instant confirmedAt, long version, String sourceType, String warehouseCode,
                   String warehouseName) { }

    /** {@code availableCount}: the AVAILABLE vehicles of the type at the plan's warehouse (BR-12, XR-1). */
    record VehicleTypeChoice(UUID vehicleTypeId, String code, String name, String kind, int availableCount,
                             String status) { }

    /**
     * {@code ridesWithShipmentIds} (WF-05 redelivery review round 2 N2): the shipments this one must leave with -
     * returned goods riding with the next batch and that batch's own shipments - in the same plan, a rider on a vehicle
     * carrying the batch; empty when none.
     */
    record ShipmentInPlan(UUID shipmentId, String code, UUID orderId, String orderNumber,
                          boolean allowPartialShipment, int packageCount, List<UUID> ridesWithShipmentIds) { }

    /** The dispatch load a confirmed vehicle became (PLANNED until PR E books it). */
    record LoadRef(UUID loadId, String code, String status) { }

    /** {@code needsRecalculation}: parcels were taken out of it (an order cancelled); recalculate before confirming. */
    record VehicleSummary(int seq, UUID loadPlanVehicleId, UUID vehicleTypeId, String code, int packageCount,
                          long usedVolumeMm3, BigDecimal usedWeightKg, BigDecimal volumeFillPct,
                          BigDecimal weightFillPct, LoadRef load, boolean needsRecalculation) { }

    /** {@code byName}: the display name of {@code by}, who accepted the unplaced parcels; null if unknown. */
    record Acknowledgement(Instant at, UUID by, String note, String byName) { }

    /**
     * {@code controlledCancelled}: the plan, or a vehicle of it, was once called off under control (SCRUM-474
     * UNLOAD-REOPEN): it counts as "loading started" for good - neither reopened nor cancelled the plain way.
     * {@code warehouseCode} and {@code warehouseName} name {@code warehouseId} (null only if the warehouse is unknown).
     * A plan has no destination warehouse: transfers between warehouses were removed by the rescope.
     * {@code consolidationAllowed} (VC-13): the consolidation switch as it stood when the plan was created; false, the
     * plan carries one customer's goods to one address.
     */
    record PlanDetail(UUID loadPlanId, String code, UUID warehouseId, String sourceType, String selectionMode,
                      String status, String note, List<VehicleTypeChoice> vehicleTypes,
                      List<ShipmentInPlan> shipments, List<VehicleSummary> vehicles, List<ParcelView> packages,
                      int packageCount, int placedCount, int unplacedCount, Acknowledgement unplacedAcknowledgement,
                      Instant calculatedAt, Map<String, Object> solverMeta, Instant confirmedAt, Instant reopenedAt,
                      String reopenReason, Instant dispatchedAt, Instant cancelledAt, String cancelReason,
                      Instant createdAt, long version, String cancelReasonCode,
                      List<PendingUnload> pendingUnloads, boolean controlledCancelled, String warehouseCode,
                      String warehouseName, boolean consolidationAllowed) { }

    /**
     * A parcel still to be scanned off a vehicle of this plan that was called off after loading started (SCRUM-474
     * UNLOAD-DESIGN points 4-5): locked until then. {@code loadId} is where to scan it off ({@code POST
     * /loads/{loadId}/unloads}); {@code shipmentCode} is the shipment's code.
     */
    record PendingUnload(UUID loadId, String loadCode, Integer vehicleSeq, UUID packageId, String labelCode,
                         UUID shipmentId, String shipmentCode, String reasonCode, String reason,
                         Instant requestedAt) { }

    // ---- reconciliation (design v2 §1 "nesting-reconcile": pieces in = placed + unplaced) ---------------------------

    /**
     * @param packagesIn  parcels the plan holds, plus those it left behind at confirmation
     * @param leftBehind  of the unplaced, those released at confirmation (back at the dispatch area)
     * @param notInPlan   parcels of the shipment or order (sealed, not voided) the plan does not hold: in another
     *                    plan, or left behind by an earlier one
     */
    record PieceCount(String key, String code, int packagesIn, int placed, int unplaced, int leftBehind,
                      int notInPlan, boolean balanced) { }

    /** {@code vsEstimate}: the comparison with the orders' current advisory estimates (design v2 §5). */
    record Reconciliation(PieceCount pieceCheck, List<PieceCount> shipments, List<PieceCount> orders,
                          EstimateComparison vsEstimate) { }

    /** Estimated against actual, for one vehicle type; {@code code} is the type's code. */
    record VehicleCount(String code, int estimated, int actual) { }

    /**
     * Boxes of one order line: estimated ({@code cartons x kitParts} of the estimate line) against the parcels of the
     * plan holding units of it (a parcel holding several lines counts for each; a kit part counts for its kit's line).
     */
    record LineCount(UUID orderLineId, String sku, long estimated, int actual) { }

    /** {@code deltaPct}: (actual - estimated) / estimated x 100, two decimals; null when nothing was estimated. */
    record Measure(BigDecimal estimated, BigDecimal actual, BigDecimal deltaPct) { }

    /** One order's current estimate and the vehicles it planned on its own: information only in a multi-order plan. */
    record OrderEstimate(UUID orderId, UUID estimateId, List<VehicleCount> vehiclesByType) { }

    /**
     * The plan against the CURRENT estimate of each of its orders (design v2 §5 {@code vsEstimate}).
     *
     * <p>Only what can be compared is: parcels, volume, weight and boxes by line count the plan's parcels of the orders
     * that HAVE a current estimate; orders without one are listed in {@code notEstimated} and left out. Vehicle counts
     * are compared only in a single-order plan - each estimate planned its order alone, so in a multi-order plan the
     * sum of the estimates' vehicles says nothing about the shared trucks; there {@code vehiclesByType} is empty and
     * {@code orders} reports each estimate's vehicles for information.</p>
     *
     * @param estimateIds     the current estimates compared
     * @param notEstimated    orders of the plan with no current estimate (flag {@code NO_ESTIMATE}); not compared
     * @param vehiclesCompared whether vehicle counts were compared (a single-order plan with its estimate)
     * @param vehiclesByType  estimated against actual per vehicle type; empty unless {@code vehiclesCompared}
     * @param orders          each estimated order's own estimate and vehicles
     * @param volumeMm3       estimated box volume against the volume of the estimated orders' parcels
     * @param weightKg        estimated weight against the weight of the estimated orders' parcels
     * @param flags           {@code NO_ESTIMATE}, {@code ESTIMATE_INCOMPLETE} (an estimate left lines out for missing
     *                        sizes, LP2-3), {@code ESTIMATE_UNPLACED} (the estimate itself left boxes out),
     *                        {@code MORE_VEHICLES}, {@code FEWER_VEHICLES} (single-order plans only),
     *                        {@code MORE_PARCELS}, {@code FEWER_PARCELS}, {@code VOLUME_ABOVE}, {@code WEIGHT_ABOVE}
     *                        (more than 10 % above the estimate)
     */
    record EstimateComparison(List<UUID> estimateIds, List<UUID> notEstimated, boolean vehiclesCompared,
                              List<VehicleCount> vehiclesByType, List<OrderEstimate> orders,
                              List<LineCount> cartonsByLine, Measure volumeMm3, Measure weightKg,
                              List<String> flags) { }

    // ---- commands --------------------------------------------------------------------------------------------------

    /**
     * @param sourceType       ORDER, the default and the only value: transfers between warehouses were removed
     * @param fillOrderLineIds the order lines ticked as filler cargo ("hàng chèn"; PRIORITY_FILL only, RTM-LPGROUP);
     *                         null or empty: all main cargo
     */
    record CreatePlan(UUID requestId, UUID warehouseId, List<UUID> shipmentIds, List<UUID> vehicleTypeIds,
                      String selectionMode, String note, String sourceType, List<UUID> fillOrderLineIds) {

        public CreatePlan(UUID requestId, UUID warehouseId, List<UUID> shipmentIds, List<UUID> vehicleTypeIds,
                          String selectionMode, String note, String sourceType) {
            this(requestId, warehouseId, shipmentIds, vehicleTypeIds, selectionMode, note, sourceType, null);
        }

        public CreatePlan(UUID requestId, UUID warehouseId, List<UUID> shipmentIds, List<UUID> vehicleTypeIds,
                          String selectionMode, String note) {
            this(requestId, warehouseId, shipmentIds, vehicleTypeIds, selectionMode, note, null, null);
        }
    }

    /**
     * @param fillOrderLineIds the order lines ticked as filler cargo (PRIORITY_FILL only); null keeps the plan's choice
     *                         (none under another mode)
     */
    record Inputs(Long expectedVersion, List<UUID> shipmentIds, List<UUID> vehicleTypeIds, String selectionMode,
                  List<UUID> fillOrderLineIds) {

        public Inputs(Long expectedVersion, List<UUID> shipmentIds, List<UUID> vehicleTypeIds, String selectionMode) {
            this(expectedVersion, shipmentIds, vehicleTypeIds, selectionMode, null);
        }
    }

    /**
     * A parcel's place in a manual edit: corner and placed sizes; {@code orientation} optional - the sizes decide, and
     * an orientation that does not give them is {@code ROTATION_NOT_ALLOWED}.
     */
    record BoxPosition(UUID ref, int xMm, int yMm, int zMm, int wMm, int hMm, int dMm, String orientation) { }

    record VehicleBoxes(int seq, List<BoxPosition> boxes) { }

    record PlacementEdit(Long expectedVersion, List<VehicleBoxes> vehicles, List<UUID> tray) { }

    // ---- operations ------------------------------------------------------------------------------------------------

    /**
     * Full-truckload shipments of the warehouse waiting for dispatch, with the parcels free to plan. With
     * {@code loadPlanId} naming a plan created while consolidation was off that already holds shipments, only the
     * shipments of that plan's delivery key (VC-13).
     */
    default List<CandidateShipment> candidates(UUID warehouseId, UUID loadPlanId) {
        return candidates(warehouseId, loadPlanId, null);
    }

    /** As {@link #candidates(UUID, UUID)}; {@code sourceType} may only be ORDER (or absent). */
    List<CandidateShipment> candidates(UUID warehouseId, UUID loadPlanId, String sourceType);

    /**
     * A new DRAFT plan, idempotent by {@code requestId}; shipments and vehicle types may be given at once. The plan
     * keeps the consolidation switch as it stands now (VC-13).
     *
     * @throws com.stockflow.common.error.BusinessException 409 {@code LOAD_PLAN_CONSOLIDATION_OFF} for shipments of
     *         several customers or addresses while consolidation is off
     */
    PlanDetail create(CreatePlan request, CurrentUser actor);

    PageResponse<PlanRow> list(UUID warehouseId, String status, String search, int page, int size);

    PlanDetail get(UUID loadPlanId);

    /**
     * The shipments (whole), vehicle types and mode; from PLANNED back to DRAFT (09 §5), dropping the layout at once.
     * 409 {@code LOAD_PLAN_CONSOLIDATION_OFF} for shipments of several customers or addresses in a plan created while
     * consolidation was off. The web does not call it on a plan that has vehicles: it shows the change as a preview
     * first ({@link #previewCalculation} with inputs, XEP-THU); this stays for a plan with none and for other clients.
     */
    PlanDetail setInputs(UUID loadPlanId, Inputs inputs, CurrentUser actor);

    /**
     * Takes one whole shipment out of a PLANNED plan (09 §4.2 step 9; RTM 09A-158): its parcels go back to the dispatch
     * area and only the vehicles that carried them change - left empty, a vehicle leaves the plan; otherwise it waits
     * to be recalculated ({@code needsRecalculation}). The plan stays PLANNED. A confirmed plan is reopened first.
     *
     * @throws com.stockflow.common.error.BusinessException {@code INVALID_LOAD_PLAN_TRANSITION} when not PLANNED;
     *         {@code LOAD_PLAN_SHIPMENT_NOT_IN_PLAN}; {@code OPTIMISTIC_LOCK}
     */
    PlanDetail removeShipment(UUID loadPlanId, UUID shipmentId, Long expectedVersion, CurrentUser actor);

    /**
     * Runs the planner over the whole plan and stores the result at once: PLANNED, replacing the stored layout and any
     * manual edit. The web calls it for a plan with no vehicle yet; once the plan has vehicles it shows the result as a
     * preview first and stores it only on the dispatcher's word ({@link #previewCalculation}, XEP-THU).
     */
    PlanDetail calculate(UUID loadPlanId, Long expectedVersion, CurrentUser actor);

    /** The vehicle as the 3D viewer's {@link Layout} (FE #71), built by {@code Layouts.of} as the estimate's are. */
    Layout layout(UUID loadPlanId, int seq);

    List<Layout> layouts(UUID loadPlanId);

    /** A manual edit of the whole plan, all or nothing (BR-11): 422 PLACEMENT_RULE_VIOLATION. */
    PlanDetail editPlacements(UUID loadPlanId, PlacementEdit edit, CurrentUser actor);

    /**
     * Re-solves one vehicle with its parcels and, optionally, parcels taken from the tray, and stores it at once,
     * replacing that vehicle's layout. The web shows it as a preview first ({@link #previewVehicle}, XEP-THU).
     */
    PlanDetail recalculateVehicle(UUID loadPlanId, int seq, Long expectedVersion, List<UUID> addPackageIds,
                                  CurrentUser actor);

    // ---- previews: "tính thử rồi mới lưu" (XEP-THU, owner decision 04/12/2026) ----------------------------------------

    /**
     * A calculation shown before it is stored. {@code plan} is the plan as it would be saved - {@code version} is
     * {@code baseVersion}, the vehicles carry throwaway ids and {@code load} is null; it is never stored as such - and
     * {@code layouts} is every vehicle of that plan for the 3D viewer. {@code kind} is {@code PLAN},
     * {@code PLAN_WITH_INPUTS} or {@code VEHICLE}; {@code vehicleSeq} is set for the last only.
     */
    record Preview(UUID previewId, String kind, Integer vehicleSeq, long baseVersion, Instant expiresAt,
                   PlanDetail plan, List<Layout> layouts) { }

    /**
     * What accepting a preview stored: the plan as it is now and what the preview was ({@code kind},
     * {@code vehicleSeq}), so the audit entry can say it. The web answers {@code plan} alone.
     */
    record AcceptedPreview(PlanDetail plan, String kind, Integer vehicleSeq) { }

    /**
     * The planner over the whole plan, shown and not stored (DRAFT or PLANNED). {@code inputsOrNull} changes the
     * shipments, vehicle types and mode together with the layout - {@code PLAN_WITH_INPUTS} - and is checked exactly as
     * {@link #setInputs} checks it; none: {@code PLAN}. Neither changes the plan, a parcel or a carton's measures: the
     * plan stays as it is until {@link #acceptPreview}. One live preview per plan and creator.
     *
     * @throws com.stockflow.common.error.BusinessException the refusals of {@link #calculate} and, with inputs, of
     *         {@link #setInputs}; {@code OPTIMISTIC_LOCK} when the plan moved, also during the search
     */
    Preview previewCalculation(UUID loadPlanId, Long expectedVersion, Inputs inputsOrNull, CurrentUser actor);

    /**
     * One vehicle of a PLANNED plan solved again with its parcels and, optionally, parcels from the tray, shown and not
     * stored; {@code plan} and {@code layouts} are the whole plan with that vehicle replaced. The refusals of
     * {@link #recalculateVehicle}.
     */
    Preview previewVehicle(UUID loadPlanId, int seq, Long expectedVersion, List<UUID> addPackageIds, CurrentUser actor);

    /**
     * Stores the preview's own result, as the direct calculation would have, in one transaction: only by its creator,
     * only on the version it was calculated on. The plan after it is the preview's {@code plan}, saved.
     *
     * @throws com.stockflow.common.error.BusinessException 404 {@code LOAD_PLAN_PREVIEW_NOT_FOUND} (missing, another
     *         plan's or user's, expired, or already accepted); 409 {@code OPTIMISTIC_LOCK} (not the plan's version),
     *         {@code LOAD_PLAN_PREVIEW_STALE} (the plan is not what was calculated), and for a preview with inputs the
     *         refusals of {@link #setInputs}
     */
    AcceptedPreview acceptPreview(UUID loadPlanId, UUID previewId, Long expectedVersion, CurrentUser actor);

    /** Drops the caller's own preview of the plan; any other id, user or plan is a silent no-op. */
    void discardPreview(UUID loadPlanId, UUID previewId, CurrentUser actor);

    /** BR-13; LP-4: 409 ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED when an order that may not ship in parts would. */
    PlanDetail acknowledgeUnplaced(UUID loadPlanId, Long expectedVersion, String note, CurrentUser actor);

    /** CONFIRMED; one PLANNED dispatch load per vehicle. BR-13, LP-4. */
    PlanDetail confirm(UUID loadPlanId, Long expectedVersion, CurrentUser actor);

    /** CONFIRMED back to PLANNED while no vehicle loads (BR-14); its dispatch loads are cancelled (LP-11). */
    PlanDetail reopen(UUID loadPlanId, Long expectedVersion, String reason, CurrentUser actor);

    /** CANCELLED while no vehicle loads (BR-14); its parcels and dispatch loads are released. */
    PlanDetail cancel(UUID loadPlanId, Long expectedVersion, String reason, CurrentUser actor);

    /**
     * SCRUM-474 UNLOAD-DESIGN (09 BR-14): the whole plan called off after loading started, under control - CANCELLED at
     * once with a reason code and a note; the vehicles being loaded are cancelled with their scanned parcels locked until
     * each is scanned off ({@code POST /loads/{id}/unloads}) or confirmed off by a warehouse manager.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_PLAN_VEHICLE_DISPATCHED} when a vehicle already
     *         left (cancel the others one by one); {@code INVALID_LOAD_PLAN_TRANSITION} when not CONFIRMED;
     *         {@code OPTIMISTIC_LOCK}; {@code VALIDATION_FAILED}
     */
    PlanDetail cancelControlled(UUID loadPlanId, Long expectedVersion,
                                com.stockflow.fulfillment.internal.domain.UnloadReasonCode code, String note,
                                CurrentUser actor);

    Reconciliation reconciliation(UUID loadPlanId);
}
