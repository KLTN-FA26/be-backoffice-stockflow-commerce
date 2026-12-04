package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.loadplanning.KitWarning;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The advisory load estimate (SCRUM-287 PR EST; design v2 §2, §5): how a released order's lines would load on trucks
 * or containers before anything is packed, from each SKU's carton unit. Advisory only (LP2-1): it never confirms a plan
 * and never books a vehicle - kltn-docs 09 BR-09 lets only Packed parcels into a real load plan.
 *
 * <p>Only what is still to ship is estimated: per line, its quantity less what went out in shipments not returned and
 * the units closed out of the order. Each line's carton comes from the packaging-spec resolver (LP2-2 to LP2-5); a
 * line whose item has no size or weight at any level is blocked on its own (LP2-3): left out of the plan, listed in
 * {@code missing} with its item, the estimate {@code incomplete}. Only when no line resolves is the estimate refused,
 * 422 {@code LOAD_ESTIMATE_PACKAGING_MISSING}.
 * The planner runs synchronously within {@code stockflow.fulfillment.load-planning.solver-budget} (LP2-10) and its
 * answer is mapped to the 3D viewer's {@link Layout}. A new estimate of a source supersedes the current one.</p>
 *
 * <p>An estimate belongs to the warehouse it was made for: its trucks and its stock. When Sales change the order's
 * shipping warehouse, the estimate of the old one no longer answers for the order (role screens W-3..W-6, decisions B1
 * and B2): it is superseded ({@link #supersedeAwayFrom}, on {@code OrderShippingWarehouseChanged}), no new status is
 * needed for it. Because that happens after the change committed, every read also checks the warehouse itself: the
 * current estimate is the CURRENT row <em>at the order's shipping warehouse</em> ({@link #current}), a row at another is
 * named only as stale ({@link #orderState}), an estimate planned while the warehouse changed is not stored
 * ({@link #create}), and a load plan compares only with an estimate of its own warehouse.</p>
 */
public interface LoadEstimates {

    enum SourceType {
        /** A sales order, released and not yet shipped. The only source: transfers between warehouses were removed. */
        ORDER
    }

    /**
     * What to estimate: an order, whole, or one delivery batch of it (HOP-DONG-API-2 LE). A batch is a part of its order,
     * not a source of its own: the order's warehouse scopes it and a change of that warehouse supersedes it with the
     * order's other estimates.
     *
     * @param deliveryBatchId a batch of the order's signed schedule, or null for the whole order
     */
    record Source(SourceType type, UUID id, UUID deliveryBatchId) {

        /** The whole order. */
        public Source(SourceType type, UUID id) {
            this(type, id, null);
        }
    }

    /**
     * @param sources        what to estimate; one source per estimate for now
     * @param warehouseId    optional: if given, it must be the order's own shipping warehouse (released to, or chosen by
     *                       Sales while CONFIRMED); it never chooses one - an order with none is refused (09 §4.0 step 1)
     * @param vehicleTypeIds the vehicle types the plan may use; empty: every active type
     * @param selectionMode  null: SINGLE_TYPE (docs 09 §3 default "Một loại")
     * @param fillOrderLineIds the order's lines that are filler cargo ("hàng chèn"; PRIORITY_FILL only, owner answer
     *                       RTM-LPGROUP 19/11); null or empty: every line is main cargo
     */
    record CreateEstimate(List<Source> sources, UUID warehouseId, List<UUID> vehicleTypeIds,
                          SelectionMode selectionMode, List<UUID> fillOrderLineIds) {

        /** Every line main cargo. */
        public CreateEstimate(List<Source> sources, UUID warehouseId, List<UUID> vehicleTypeIds,
                              SelectionMode selectionMode) {
            this(sources, warehouseId, vehicleTypeIds, selectionMode, null);
        }

        /** Without a target warehouse: a released order. */
        public CreateEstimate(List<Source> sources, List<UUID> vehicleTypeIds, SelectionMode selectionMode) {
            this(sources, null, vehicleTypeIds, selectionMode);
        }
    }

    /**
     * How one order line is packed, as the resolver decided.
     *
     * @param rule     the rule level used (DEFAULT_SHIPPING_UNIT, LARGEST_PACKING_UNIT)
     * @param uom      the unit the carton is (PALLET, CTN)
     * @param factor   base units per carton
     * @param quantity the units estimated: what is still to ship (ordered less shipped less closed), in base units
     * @param cartons  cartons of the line, the partial one included; each is {@code kitParts} boxes
     * @param partial  the remainder carton: a full-size carton holding fewer units (LP2-4), or null
     * @param dimsMm   one box: length, width, height in mm
     * @param weightKg one full box
     * @param kitParts boxes per carton: above 1, a kit of same-size boxes loaded together (LP2-5)
     */
    record EstimateLine(UUID orderLineId, String sku, UUID inventoryItemId, int quantity, String rule, String uom,
                        int factor, long cartons, Partial partial, Layout.Dims dimsMm, BigDecimal weightKg,
                        boolean rotatable, int kitParts) { }

    record Partial(int units, BigDecimal weightKg) { }

    /** Something the resolver skipped or noticed on a line (an incomplete packing unit). */
    record EstimateWarning(UUID orderLineId, String sku, String code, String unitOfMeasure, List<String> fields,
                           String message) { }

    /**
     * A line blocked because its item's carton has no full size and weight (LP2-3): left out of the plan; the screen
     * links to the inventory item, where the carton unit is declared.
     *
     * @param missingFields the carton's empty (or zero) fields: lengthCm, widthCm, heightCm, weightKg; all four when
     *                      the item has no active carton unit at all
     */
    record MissingLine(UUID orderLineId, String sku, UUID inventoryItemId, List<String> missingFields) { }

    /**
     * What the planner reported about its run.
     *
     * @param seed            the fixed seed: the same order, vehicle types and mode estimate the same way unless the
     *                        budget ran out ({@code budgetExhausted})
     * @param kitBalance      per vehicle, part code to how many of its boxes ride in it
     */
    record EstimateMeta(long seed, long budgetMillis, String algorithm, int setsTotal, int minVehicles,
                        boolean budgetExhausted, long elapsedMillis, long bestFoundMillis, int placedBoxes,
                        int unplacedBoxes, List<Map<String, Integer>> kitBalance, List<KitWarning> kitWarnings) { }

    /**
     * @param deliveryBatchId  the delivery batch estimated, or null for the whole order
     * @param deliveryBatchSeq that batch's place in the schedule, or null
     */
    record LoadEstimateView(UUID id, SourceType sourceType, UUID sourceId, UUID warehouseId, String status,
                            SelectionMode selectionMode, List<UUID> vehicleTypeIds, List<EstimateLine> lines,
                            List<MissingLine> missing, boolean incomplete, List<EstimateWarning> warnings,
                            List<Layout> vehicles, List<Layout.UnplacedLine> unplaced, EstimateMeta meta, Instant createdAt,
                            String createdBy, UUID deliveryBatchId, Integer deliveryBatchSeq) {

        /** An estimate of the whole order. */
        public LoadEstimateView(UUID id, SourceType sourceType, UUID sourceId, UUID warehouseId, String status,
                                SelectionMode selectionMode, List<UUID> vehicleTypeIds, List<EstimateLine> lines,
                                List<MissingLine> missing, boolean incomplete, List<EstimateWarning> warnings,
                                List<Layout> vehicles, List<Layout.UnplacedLine> unplaced, EstimateMeta meta,
                                Instant createdAt, String createdBy) {
            this(id, sourceType, sourceId, warehouseId, status, selectionMode, vehicleTypeIds, lines, missing,
                    incomplete, warnings, vehicles, unplaced, meta, createdAt, createdBy, null, null);
        }
    }

    /**
     * Estimates a source and makes it the current estimate of that source, superseding the previous one. A batch's
     * estimate supersedes only the previous estimate of that batch; the whole order's only the whole order's.
     *
     * <p>A delivery batch is estimated only while nothing of it was handed over and the order is not closed - state
     * AWAITING_STOCK or READY - so all its units are still to ship: its estimate loads exactly the batch's units.</p>
     *
     * @throws com.stockflow.common.error.BusinessException
     *         {@code NOT_FOUND} (no such order or warehouse), {@code DELIVERY_BATCH_NOT_FOUND} (a batch that is not of
     *         the order's signed schedule), {@code LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE} (a batch handed over in part or
     *         whole, delivered or closed - also when it became so while it was planned), {@code VALIDATION_FAILED} (a CONFIRMED order without a
     *         warehouse, or a released one with another), {@code LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE} (DRAFT,
     *         PENDING_PAYMENT, ON_HOLD, shipped or later, nothing left to ship - also when the order changed so while it
     *         was planned, its shipping warehouse included: an estimate of the old warehouse is never stored current),
     *         {@code OUT_OF_DATA_SCOPE}, {@code VEHICLE_TYPE_NOT_FOUND}, {@code VEHICLE_TYPE_INACTIVE},
     *         {@code LOAD_ESTIMATE_PACKAGING_MISSING} (no line resolves), {@code LOAD_ESTIMATE_TOO_MANY_CARTONS}
     */
    LoadEstimateView create(CreateEstimate command);

    /**
     * One carton line of a trial estimate (LP2-9): what an EasyCargo sheet row says. The sizes are as measured; the
     * length runs along the vehicle, as the sheet's Length does.
     *
     * @param name          what the box is (the sheet's Description): the viewer's legend and colour key; null or
     *                      blank: the group, else {@code Line <n>}
     * @param group         the sheet's Group, a label only; null or blank: none
     * @param quantity      how many identical boxes
     * @param totalWeightKg the sheet's Total weight: what all the line's boxes weigh together, shared out evenly over
     *                      them (WF4-TRIAL-EST); positive
     * @param rotatable     false keeps the box as measured (the sheet's Rotable)
     * @param fill          the sheet's "Hàng chèn": lower-priority cargo; only {@link SelectionMode#PRIORITY_FILL} reads
     *                      it (docs 09 §3 "Phân nhóm kiện chính / phụ")
     */
    record TrialLine(String name, String group, int lengthMm, int widthMm, int heightMm, int quantity,
                     BigDecimal totalWeightKg, boolean rotatable, boolean fill) { }

    /** @param vehicleTypeIds the vehicle types the plan may use; empty: every active type */
    record TrialEstimate(List<TrialLine> lines, List<UUID> vehicleTypeIds, SelectionMode selectionMode) { }

    /**
     * A trial's answer: the viewer's contract of an estimate, without the identity and packaging of a stored one
     * ({@code vehicles}, {@code unplaced}, {@code meta}).
     */
    record TrialView(SelectionMode selectionMode, List<UUID> vehicleTypeIds, List<Layout> vehicles,
                     List<Layout.UnplacedLine> unplaced, EstimateMeta meta) { }

    /**
     * The trial estimate (LP2-9; owner decisions TRIAL-FLOW 29/10, WF4-TRIAL-EST 18/11): how a pasted box list
     * loads, with no source and no packaging. The planner runs as for an estimate (same seed, budget and box cap, the
     * payload checked against the sheet's weights) in any {@link SelectionMode}, and <b>nothing is persisted</b>: no
     * estimate row, no event.
     *
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} (no line, a size, quantity or
     *         weight that is not positive), {@code VEHICLE_TYPE_NOT_FOUND}, {@code VEHICLE_TYPE_INACTIVE},
     *         {@code LOAD_ESTIMATE_TOO_MANY_CARTONS}
     */
    TrialView trial(TrialEstimate command);

    /** @throws com.stockflow.common.error.BusinessException {@code LOAD_ESTIMATE_NOT_FOUND}, {@code OUT_OF_DATA_SCOPE} */
    LoadEstimateView get(UUID id);

    /**
     * The current estimate of a source: its CURRENT row, only while that row is of the order's shipping warehouse. The
     * scope is checked against the order's shipping warehouse, not the row's, so the manager of the warehouse the
     * order moved to is answered "none" rather than refused because of the old warehouse's estimate (W-4).
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_ESTIMATE_NOT_FOUND} when it has none - also an
     *         unknown order, one with no shipping warehouse, and a CURRENT row of another warehouse that the warehouse
     *         change has not superseded yet; {@code OUT_OF_DATA_SCOPE} for an order shipping from a warehouse the
     *         caller is not assigned to
     */
    default LoadEstimateView current(SourceType sourceType, UUID sourceId) {
        return current(sourceType, sourceId, null);
    }

    /**
     * {@link #current(SourceType, UUID)} of one delivery batch of the order, or of the whole order when
     * {@code deliveryBatchId} is null: the whole order's estimate and a batch's are not each other's.
     */
    LoadEstimateView current(SourceType sourceType, UUID sourceId, UUID deliveryBatchId);

    /**
     * An estimate of another warehouse, left behind by a change of the order's shipping warehouse: labels only, so the
     * new warehouse's manager learns that an estimate existed and must be made again, never its figures (W-5).
     *
     * @param warehouseCode the warehouse's prefix, the short code its locations and documents start with
     */
    record StaleEstimate(UUID estimateId, UUID warehouseId, String warehouseCode, String warehouseName,
                         Instant createdAt, String createdBy) { }

    /**
     * Where an order stands for estimating at its shipping warehouse.
     *
     * @param current the CURRENT estimate at the shipping warehouse, or null
     * @param stale   when {@code current} is null and the order's newest estimate (any status) is of another
     *                warehouse: that estimate; else null
     */
    record OrderEstimateState(UUID orderId, UUID shippingWarehouseId, LoadEstimateView current,
                              StaleEstimate stale) { }

    /**
     * The order's estimate state at its shipping warehouse (W-5): what the order page shows, including "the estimate
     * of warehouse X is stale, estimate again".
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} for an unknown order,
     *         {@code LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN}, {@code OUT_OF_DATA_SCOPE} for an order shipping from a
     *         warehouse the caller is not assigned to
     */
    default OrderEstimateState orderState(UUID orderId) {
        return orderState(orderId, null);
    }

    /**
     * {@link #orderState(UUID)} of one delivery batch of the order, or of the whole order when {@code deliveryBatchId}
     * is null: the current and the stale estimate are those of that part only.
     */
    OrderEstimateState orderState(UUID orderId, UUID deliveryBatchId);

    /**
     * The CURRENT whole-order estimates of these orders, by order id, <b>without any scope check</b>: for a caller whose
     * own read is already limited to one warehouse and that keeps only the estimates of it (a load plan's
     * reconciliation, which compares a plan with the whole order only). A batch's estimate is never one of them. An
     * order with none is absent. One statement.
     */
    Map<UUID, LoadEstimateView> currentOfOrders(Collection<UUID> orderIds);

    /**
     * The order now ships from {@code warehouseId}: every CURRENT estimate of it made for another warehouse - the whole
     * order's and every batch's - is superseded, under the same advisory locks storing an estimate takes (the order's,
     * and each batch's whose estimate is current), so neither can miss the other. An estimate of {@code warehouseId} - made after the change - is never touched, nor one of the warehouse the
     * order ships from when this runs (a later change back, whose own event follows). Idempotent: a repeated call finds
     * nothing left to supersede.
     *
     * @return how many estimates were superseded
     */
    int supersedeAwayFrom(UUID orderId, UUID warehouseId);
}
