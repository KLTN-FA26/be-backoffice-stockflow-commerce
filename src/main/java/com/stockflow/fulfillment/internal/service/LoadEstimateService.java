package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanMeta;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layouts;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitDistribution;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.LoadEstimateJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.LoadEstimateJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.inventory.api.HoldView;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.PackagingRequest;
import com.stockflow.inventory.api.PackagingSpec;
import com.stockflow.inventory.api.PackagingSpecResolver;
import com.stockflow.order.api.DeliveryBatchEstimates;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;

/**
 * See {@link LoadEstimates}. Three steps, and only the first and last touch the database:
 *
 * <ol>
 *   <li><b>Read</b> (one read-only transaction): the order, its eligibility and warehouse scope, what is still to
 *       ship per line, the vehicle types, every line's packaging through the resolver. Lines with nothing to measure
 *       are set aside (LP2-3); when no line is left, 422.</li>
 *   <li><b>Plan</b>, outside any transaction: the solver may take its whole budget (LP2-10, synchronous), and a
 *       database connection held for those seconds would be a connection the warehouse floor does not have.</li>
 *   <li><b>Store</b> (one short transaction): the order's row lock is taken and the order checked again - still in a
 *       state that may be estimated, same shipping warehouse, same units left to ship - so an order cancelled,
 *       shipped, packed further or moved to another warehouse while it was planned is answered 409 and nothing is
 *       saved. Then, under an advisory lock on the source - the order's, or the batch's for a batch's estimate - the
 *       current estimate of the same part is superseded and the new one inserted, so the one-current index never sees
 *       two. The answer is read back as stored.</li>
 * </ol>
 *
 * <p>Changing the shipping warehouse takes the order's row lock too, so the store step either commits before the change
 * (and the change's listener supersedes the estimate, {@link #supersedeAwayFrom}, under the same advisory lock) or
 * reads the new warehouse and refuses: a CURRENT estimate of the old warehouse is never written after the change.</p>
 *
 * <p>The seed is fixed: the same order, vehicle types and mode give the same estimate, unless the budget ran out
 * ({@code meta.budgetExhausted}), when the plan is the best found so far.</p>
 */
@Service
class LoadEstimateService implements LoadEstimates {

    /** The planner's seed for every estimate: 0 draws exactly what the lead's Python solver drew. */
    static final long SEED = 0L;

    /**
     * Decimals of a trial carton's weight, the line's total weight shared out over its boxes: enough that a gram
     * shared by 3 000 boxes is still a positive weight, as the planner requires.
     */
    static final int TRIAL_WEIGHT_SCALE = 9;

    /**
     * Where an estimate makes sense: CONFIRMED or AWAITING_STOCK (the release dialog estimates before releasing, design
     * v2 §2, with the warehouse it is about to choose - an order waiting for stock is released from it too, 4A-6),
     * released to the warehouse, and partly fulfilled (its remaining units only). DRAFT, PENDING_PAYMENT, ON_HOLD and
     * everything from SHIPPED on are refused.
     */
    private static final Set<OrderStatus> ESTIMABLE = EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.AWAITING_STOCK,
            OrderStatus.READY_TO_FULFILL, OrderStatus.PICKING, OrderStatus.PACKED, OrderStatus.PARTIALLY_FULFILLED);

    /**
     * The delivery batches that may be estimated (HOP-DONG-API-2 LE): nothing of them handed over and the order not
     * closed, so every unit of the batch is still to ship and the batch's units are what its trucks load. A batch in
     * delivery is on its load plan already.
     */
    private static final Set<String> ESTIMABLE_BATCH = Set.of("AWAITING_STOCK", "READY");

    private static final TypeReference<List<EstimateLine>> LINES = new TypeReference<>() { };
    private static final TypeReference<List<EstimateWarning>> WARNINGS = new TypeReference<>() { };
    private static final TypeReference<List<MissingLine>> MISSING = new TypeReference<>() { };
    private static final TypeReference<List<Layout>> VEHICLES = new TypeReference<>() { };
    private static final TypeReference<List<Layout.UnplacedLine>> UNPLACED = new TypeReference<>() { };
    private static final TypeReference<List<UUID>> IDS = new TypeReference<>() { };

    private final LoadEstimateJpaRepository estimates;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final AvailableVehicles availableVehicles;
    private final OrderService orders;
    /** A delivery batch's state and units (HOP-DONG-API-2 LE). */
    private final DeliveryBatchEstimates batches;
    private final PackagingSpecResolver packaging;
    /** The LPN cartons allocated to an order's lines (09 §4.0 step 2). */
    private final InventoryService inventory;
    /** The labels of the warehouse a stale estimate was made for (W-5). */
    private final WarehouseService warehouses;
    private final ObjectMapper json;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    private final Duration budget;
    private final Duration wallLimit;
    private final LoadPlanner planner = new LoadPlanner();

    LoadEstimateService(LoadEstimateJpaRepository estimates, VehicleTypeJpaRepository vehicleTypes,
                        AvailableVehicles availableVehicles,
                        OrderService orders, DeliveryBatchEstimates batches, PackagingSpecResolver packaging,
                        InventoryService inventory, WarehouseService warehouses, ObjectMapper json,
                        PlatformTransactionManager transactionManager,
                        @Value("${stockflow.fulfillment.load-planning.solver-budget:PT5S}") Duration budget,
                        @Value("${stockflow.fulfillment.load-planning.solver-wall-limit:PT12S}") Duration wallLimit) {
        this.estimates = estimates;
        this.vehicleTypes = vehicleTypes;
        this.availableVehicles = availableVehicles;
        this.orders = orders;
        this.batches = batches;
        this.packaging = packaging;
        this.inventory = inventory;
        this.warehouses = warehouses;
        this.json = json;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(transactionManager);
        if (budget == null || budget.isNegative() || budget.isZero()) {
            throw new IllegalArgumentException("stockflow.fulfillment.load-planning.solver-budget must be positive");
        }
        if (wallLimit == null || wallLimit.isNegative() || wallLimit.isZero()) {
            throw new IllegalArgumentException(
                    "stockflow.fulfillment.load-planning.solver-wall-limit must be positive");
        }
        this.budget = budget;
        this.wallLimit = wallLimit;
    }

    /**
     * What the read step hands the planner, and what the store step needs from it.
     *
     * @param batchSeq  the estimated batch's place in the schedule, null for the whole order
     * @param remaining what is still to ship per line: the whole order's, or the batch's units
     */
    private record Prepared(UUID warehouseId, Integer batchSeq, Map<UUID, Integer> remaining,
                            List<UUID> vehicleTypeIds, SelectionMode mode, LoadPlanRequest request,
                            EstimateCartons.Built built, List<EstimateLine> lines, List<MissingLine> missing,
                            List<EstimateWarning> warnings) { }

    @Override
    public LoadEstimateView create(CreateEstimate command) {
        Source source = onlySource(command.sources());
        SelectionMode mode = command.selectionMode() == null ? SelectionMode.SINGLE_TYPE : command.selectionMode();
        List<UUID> fillLines = command.fillOrderLineIds() == null ? List.of() : command.fillOrderLineIds();
        if (!fillLines.isEmpty() && mode != SelectionMode.PRIORITY_FILL) {
            // 09 §3: the main / filler split is the input of "Ưu tiên + hàng chèn" only.
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Filler lines are chosen only for PRIORITY_FILL",
                    List.of(new FieldError("fillOrderLineIds", "only with PRIORITY_FILL", "FILL_NOT_IN_MODE")));
        }
        Prepared prepared = reads.execute(s -> prepare(source.id(), source.deliveryBatchId(), command.warehouseId(),
                command.vehicleTypeIds(), mode, fillLines));

        LoadPlanResult result = planner.plan(prepared.request());
        Layouts.Mapped mapped = Layouts.of(prepared.request(), result,
                carton -> prepared.built().labels().get(carton.ref()));

        ObjectNode layout = json.createObjectNode();
        layout.set("vehicles", json.valueToTree(mapped.vehicles()));
        layout.set("unplaced", json.valueToTree(mapped.unplaced()));
        layout.set("meta", json.valueToTree(meta(result)));

        UUID batchId = source.deliveryBatchId();
        UUID id = writes.execute(s -> {
            recheck(source.id(), batchId, prepared);
            estimates.lockSource(lockKey(source.id(), batchId));
            // Only the same part's estimate: a batch's estimate and the whole order's live side by side.
            List<LoadEstimateJpaEntity> current = currentRow(source.id(), batchId).stream().toList();
            current.forEach(LoadEstimateJpaEntity::supersede);
            // Hibernate flushes inserts before updates: the old row must leave CURRENT first.
            estimates.saveAllAndFlush(current);
            LoadEstimateJpaEntity row = estimates.saveAndFlush(new LoadEstimateJpaEntity(Identifiers.newId(),
                    source.type().name(), source.id(), batchId, prepared.batchSeq(), prepared.warehouseId(),
                    json.valueToTree(prepared.vehicleTypeIds()), prepared.mode().name(),
                    json.valueToTree(prepared.lines()), layout, json.valueToTree(prepared.warnings()),
                    json.valueToTree(prepared.missing())));
            return row.getId();
        });
        // Read back as stored, so the answer is exactly what GET answers later (numbers as the JSON column keeps them).
        return reads.execute(s -> view(estimates.findById(id).orElseThrow()));
    }

    /**
     * LP2-9: the trial. Only the vehicle types are read; the planner then runs outside any transaction and its answer
     * is mapped and returned - there is no write step, so nothing can be left behind (no estimate row, no event).
     * WF4-TRIAL-EST: each box weighs its line's total weight over its quantity and the payload holds (BR-10), and the
     * mode is any of the docs' modes. A line's boxes share the line's {@code sourceRef}, which is what
     * {@link SelectionMode#KEEP_LINES} keeps together; the sheet's "Hàng chèn" flag is read only by
     * {@link SelectionMode#PRIORITY_FILL} (docs 09 §3: the main / fill split is that mode's input only).
     */
    @Override
    public TrialView trial(TrialEstimate command) {
        List<TrialLine> lines = command.lines();
        if (lines == null || lines.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A trial estimate needs at least one line",
                    List.of(new FieldError("lines", "must hold at least one line", "NotEmpty")));
        }
        long boxes = 0;
        for (int i = 0; i < lines.size(); i++) {
            TrialLine l = lines.get(i);
            if (l == null || l.lengthMm() <= 0 || l.widthMm() <= 0 || l.heightMm() <= 0 || l.quantity() <= 0
                    || l.totalWeightKg() == null || l.totalWeightKg().signum() <= 0) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Line " + (i + 1)
                        + " needs positive sizes, quantity and weight", List.of(new FieldError("lines[" + i + "]",
                        "sizes, quantity and total weight must be positive", "Positive")));
            }
            boxes += l.quantity();
        }
        if (boxes > EstimateCartons.MAX_BOXES) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_TOO_MANY_CARTONS,
                    "The list makes " + boxes + " boxes; an estimate places at most " + EstimateCartons.MAX_BOXES);
        }
        SelectionMode mode = command.selectionMode() == null ? SelectionMode.SINGLE_TYPE : command.selectionMode();
        // A carton list ships from no warehouse yet: the vehicles of every warehouse count (XR-1).
        List<VehicleSpec> types = reads.execute(s -> vehicleSpecs(command.vehicleTypeIds(), null));

        List<CargoPackage> cartons = new ArrayList<>();
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            TrialLine l = lines.get(i);
            String group = l.group() == null || l.group().isBlank() ? null : l.group().strip();
            String name = l.name() != null && !l.name().isBlank() ? l.name().strip()
                    : group != null ? group : "Line " + (i + 1);
            String lineRef = "T" + (i + 1);
            BigDecimal weight = boxWeight(l.totalWeightKg(), l.quantity());
            boolean fill = mode == SelectionMode.PRIORITY_FILL && l.fill();
            for (int n = 1; n <= l.quantity(); n++) {
                String ref = lineRef + "#" + n;
                cartons.add(new CargoPackage(ref, lineRef, l.lengthMm(), l.widthMm(), l.heightMm(), weight,
                        l.rotatable(), name, null, group, fill));
                labels.put(ref, name);
            }
        }
        LoadPlanRequest request = new LoadPlanRequest(cartons, types, mode, List.of(), KitDistribution.AUTO, false,
                null, SEED, budget, wallLimit, false);
        LoadPlanResult result = planner.plan(request);
        Layouts.Mapped mapped = Layouts.of(request, result, c -> labels.get(c.ref()));
        return new TrialView(mode, types.stream().map(VehicleSpec::typeId).toList(), mapped.vehicles(),
                mapped.unplaced(), meta(result));
    }

    /** One box of a trial line: the line's total weight shared out evenly, never rounded down to nothing. */
    static BigDecimal boxWeight(BigDecimal totalWeightKg, int quantity) {
        BigDecimal each = totalWeightKg.divide(BigDecimal.valueOf(quantity), TRIAL_WEIGHT_SCALE, RoundingMode.HALF_UP);
        return each.signum() > 0 ? each : BigDecimal.ONE.movePointLeft(TRIAL_WEIGHT_SCALE);
    }

    /**
     * Under the order's row lock: the order may still be estimated, from the same shipping warehouse, with the same
     * units left to ship as when it was read. Otherwise the plan answers a question nobody asks any more: 409, nothing
     * saved. The shipping warehouse is the one it was released to or, before release, the one Sales chose: comparing
     * only the released one let an estimate planned while Sales changed a CONFIRMED order's warehouse be stored current
     * for the old warehouse (decision B2). A batch is read again too: handed over or closed meanwhile, it is no longer
     * one to estimate; its units changed (the rest of a line closed), the plan loads the wrong cartons.
     */
    private void recheck(UUID orderId, UUID batchId, Prepared prepared) {
        OrderStatus status = orders.lockedStatus(orderId).orElse(null);
        OrderSummary order = status == null ? null : orders.findById(orderId).orElse(null);
        if (order == null || !ESTIMABLE.contains(status)) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE, "The order became " + status
                    + " while it was estimated; nothing was saved");
        }
        Map<UUID, Integer> remainingNow;
        if (batchId == null) {
            remainingNow = remaining(order);
        } else {
            remainingNow = remaining(batches.batch(orderId, batchId)
                    .filter(b -> ESTIMABLE_BATCH.contains(b.state()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE, "The "
                            + "delivery batch was handed over or closed while it was estimated; nothing was saved")));
        }
        if (!prepared.warehouseId().equals(shippingWarehouse(order)) || !remainingNow.equals(prepared.remaining())) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE, "Order " + order.orderNumber()
                    + " changed while it was estimated (shipping warehouse changed, released elsewhere, shipped or "
                    + "closed in part); estimate again");
        }
    }

    /** The advisory lock storing an estimate takes: the order's for the whole order, the batch's for a batch. */
    static String lockKey(UUID orderId, UUID batchId) {
        String order = SourceType.ORDER + ":" + orderId;
        return batchId == null ? order : order + ":" + batchId;
    }

    /** The CURRENT estimate of the whole order ({@code batchId} null) or of one of its batches. */
    private Optional<LoadEstimateJpaEntity> currentRow(UUID orderId, UUID batchId) {
        return batchId == null
                ? estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus(SourceType.ORDER.name(),
                        orderId, LoadEstimateJpaEntity.CURRENT)
                : estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdAndStatus(SourceType.ORDER.name(), orderId,
                        batchId, LoadEstimateJpaEntity.CURRENT);
    }

    /** The warehouse the order ships from: the one it was released to, else the one Sales chose; null when none. */
    private UUID shippingWarehouse(OrderSummary order) {
        return order.warehouseId() != null ? order.warehouseId()
                : orders.shippingWarehouseId(order.orderId()).orElse(null);
    }

    @Override
    @Transactional(readOnly = true)
    public LoadEstimateView get(UUID id) {
        LoadEstimateJpaEntity row = estimates.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_ESTIMATE_NOT_FOUND));
        WarehouseScope.requireWarehouse(row.getWarehouseId());
        return view(row);
    }

    @Override
    @Transactional(readOnly = true)
    public LoadEstimateView current(SourceType sourceType, UUID sourceId, UUID deliveryBatchId) {
        if (sourceType == null || sourceId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "sourceType and sourceId are required",
                    List.of(new FieldError(sourceType == null ? "sourceType" : "sourceId", "is required",
                            "NotNull")));
        }
        // The scope is the order's warehouse, not the row's: the new warehouse's manager is answered "none" for an
        // estimate the old warehouse left behind, rather than refused because of it (W-4).
        UUID shipping = orders.shippingWarehouseId(sourceId).orElse(null);
        if (shipping != null) {
            WarehouseScope.requireWarehouse(shipping);
        }
        return currentAt(sourceId, deliveryBatchId, shipping).map(this::view)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_ESTIMATE_NOT_FOUND,
                        "No current load estimate of " + sourceType + " " + sourceId
                                + (deliveryBatchId == null ? "" : " batch " + deliveryBatchId)));
    }

    @Override
    @Transactional(readOnly = true)
    public OrderEstimateState orderState(UUID orderId, UUID deliveryBatchId) {
        UUID shipping = orders.shippingWarehouseId(orderId).orElse(null);
        if (shipping == null) {
            if (orders.holdStates(List.of(orderId)).isEmpty()) {
                throw new NotFoundException("Order", orderId);
            }
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN, "The order has no shipping "
                    + "warehouse yet: choose it before estimating its load");
        }
        WarehouseScope.requireWarehouse(shipping);
        Optional<LoadEstimateJpaEntity> current = currentAt(orderId, deliveryBatchId, shipping);
        if (current.isPresent()) {
            return new OrderEstimateState(orderId, shipping, view(current.get()), null);
        }
        // The newest estimate, whatever its status: superseded by the warehouse change, or still CURRENT while the
        // change's listener has not run. One of the shipping warehouse itself is no stale estimate to name.
        Optional<LoadEstimateJpaEntity> newest = deliveryBatchId == null
                ? estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullOrderByCreatedAtDescIdDesc(
                        SourceType.ORDER.name(), orderId)
                : estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdOrderByCreatedAtDescIdDesc(
                        SourceType.ORDER.name(), orderId, deliveryBatchId);
        StaleEstimate stale = newest
                .filter(row -> !shipping.equals(row.getWarehouseId()))
                .map(this::stale)
                .orElse(null);
        return new OrderEstimateState(orderId, shipping, null, stale);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, LoadEstimateView> currentOfOrders(Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, LoadEstimateView> out = new LinkedHashMap<>();
        estimates.findAllBySourceTypeAndSourceIdInAndDeliveryBatchIdIsNullAndStatus(SourceType.ORDER.name(),
                Set.copyOf(orderIds), LoadEstimateJpaEntity.CURRENT)
                .forEach(row -> out.put(row.getSourceId(), view(row)));
        return out;
    }

    @Override
    @Transactional
    public int supersedeAwayFrom(UUID orderId, UUID warehouseId) {
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(warehouseId, "warehouseId");
        estimates.lockSource(lockKey(orderId, null));
        // A batch's estimate is stored under the batch's own lock: take that of every batch with a current estimate,
        // in one order, before reading any row - a row read before its lock could be superseded by the store holding
        // it and then saved stale here. A batch estimated for the first time meanwhile is of the warehouse the order
        // ships from now (its store read that under the order's row lock), which is spared anyway.
        estimates.findBatchIdsBySourceAndStatus(SourceType.ORDER.name(), orderId, LoadEstimateJpaEntity.CURRENT)
                .stream().map(batchId -> lockKey(orderId, batchId)).sorted().forEach(estimates::lockSource);
        // Read after the locks: an estimate stored meanwhile is seen. The warehouse the order ships from now is spared
        // as well as the event's: when the order went back to its first warehouse before this ran, the estimate of
        // that warehouse answers for it again, and the later change's own event supersedes the rest.
        UUID shippingNow = orders.shippingWarehouseId(orderId).orElse(null);
        List<LoadEstimateJpaEntity> away = estimates.findAllBySourceTypeAndSourceIdAndStatus(SourceType.ORDER.name(),
                        orderId, LoadEstimateJpaEntity.CURRENT).stream()
                .filter(row -> !warehouseId.equals(row.getWarehouseId())
                        && (shippingNow == null || !shippingNow.equals(row.getWarehouseId())))
                .toList();
        away.forEach(LoadEstimateJpaEntity::supersede);
        estimates.saveAll(away);
        return away.size();
    }

    /**
     * The CURRENT estimate of the order ({@code batchId} null) or of one of its batches, when it is of
     * {@code warehouseId}: one of another warehouse answers nothing.
     */
    private Optional<LoadEstimateJpaEntity> currentAt(UUID orderId, UUID batchId, UUID warehouseId) {
        if (warehouseId == null) {
            return Optional.empty();
        }
        return currentRow(orderId, batchId).filter(row -> warehouseId.equals(row.getWarehouseId()));
    }

    private StaleEstimate stale(LoadEstimateJpaEntity row) {
        WarehouseView warehouse = row.getWarehouseId() == null ? null
                : warehouses.findWarehouse(row.getWarehouseId()).orElse(null);
        return new StaleEstimate(row.getId(), row.getWarehouseId(), warehouse == null ? null : warehouse.prefix(),
                warehouse == null ? null : warehouse.name(), row.getCreatedAt(), row.getCreatedBy());
    }

    // ------------------------------------------------------------------ read

    private static Source onlySource(List<Source> sources) {
        if (sources == null || sources.size() != 1 || sources.getFirst() == null
                || sources.getFirst().type() == null || sources.getFirst().id() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Exactly one source is estimated at a time",
                    List.of(new FieldError("sources", "must hold exactly one source with its type and id", "Size")));
        }
        return sources.getFirst();
    }

    private Prepared prepare(UUID orderId, UUID batchId, UUID requestedWarehouse, List<UUID> requestedTypes,
                             SelectionMode mode, List<UUID> fillOrderLineIds) {
        OrderSummary order = orders.findById(orderId).orElseThrow(() -> new NotFoundException("Order", orderId));
        UUID warehouseId = warehouseOf(order, requestedWarehouse);
        WarehouseScope.requireWarehouse(warehouseId);
        if (!ESTIMABLE.contains(order.status())) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE, "Order " + order.orderNumber()
                    + " is " + order.status() + "; an estimate is made from confirmation until everything shipped");
        }
        DeliveryBatchEstimates.BatchToEstimate batch = batchId == null ? null : batchToEstimate(order, batchId);
        Map<UUID, Integer> remaining = batch == null ? remaining(order) : remaining(batch);
        if (remaining.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE, "Order " + order.orderNumber()
                    + (batch == null ? "" : " batch " + batch.seq()) + " has nothing left to ship");
        }
        List<VehicleSpec> types = vehicleSpecs(requestedTypes, warehouseId);

        List<OrderSummary.LineSummary> lines = order.lines().stream()
                .filter(l -> remaining.containsKey(l.lineId())).toList();
        List<PackagingSpec> specs = packaging.resolveAll(lines.stream()
                .map(l -> new PackagingRequest(new Sku(l.sku()), remaining.get(l.lineId()))).toList());

        // A batch loads the cartons allocated to it only: another batch's holds go on another truck.
        Set<UUID> holdsOfBatch = batch == null ? null : orders.holdsOfBatch(orderId, batchId);
        Map<UUID, Map<String, Integer>> allocated = allocatedCartons(lines, holdsOfBatch);

        List<MissingLine> missing = new ArrayList<>();
        List<EstimateCartons.Line> resolved = new ArrayList<>();
        List<EstimateWarning> warnings = new ArrayList<>();
        List<OrderSummary.LineSummary> partlyAllocated = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            OrderSummary.LineSummary line = lines.get(i);
            PackagingSpec spec = specs.get(i);
            spec.warnings().forEach(w -> warnings.add(new EstimateWarning(line.lineId(), spec.sku(), w.code().name(),
                    w.unitOfMeasure(), w.fields(), w.message())));
            List<String> absent = missingFields(spec);
            if (!absent.isEmpty()) {
                // LP2-3: only this line is blocked; the screen links to its item.
                missing.add(new MissingLine(line.lineId(), spec.sku(), spec.inventoryItemId(), absent));
                continue;
            }
            Map<String, Integer> lpns = allocated.getOrDefault(line.lineId(), Map.of());
            int allocatedUnits = lpns.values().stream().mapToInt(Integer::intValue).sum();
            int left = remaining.get(line.lineId());
            if (lpns.isEmpty() || spec.kitParts() > 1 || allocatedUnits > left) {
                // Nothing allocated yet (or a kit, or holds the line no longer needs all of): from the packaging.
                resolved.add(new EstimateCartons.Line(line.lineId(), spec));
            } else {
                resolved.add(new EstimateCartons.Line(line.lineId(), spec, List.copyOf(lpns.keySet()), null));
                if (allocatedUnits < left) {
                    partlyAllocated.add(line);
                }
            }
        }
        if (!partlyAllocated.isEmpty()) {
            // The units of a line not allocated yet (a later delivery batch) are counted from the packaging.
            List<PackagingSpec> rests = packaging.resolveAll(partlyAllocated.stream()
                    .map(l -> new PackagingRequest(new Sku(l.sku()), remaining.get(l.lineId())
                            - allocated.get(l.lineId()).values().stream().mapToInt(Integer::intValue).sum()))
                    .toList());
            Map<UUID, PackagingSpec> restOf = new HashMap<>();
            for (int i = 0; i < partlyAllocated.size(); i++) {
                restOf.put(partlyAllocated.get(i).lineId(), rests.get(i));
            }
            resolved.replaceAll(l -> restOf.containsKey(l.orderLineId())
                    ? new EstimateCartons.Line(l.orderLineId(), l.spec(), l.allocatedLpns(), restOf.get(l.orderLineId()))
                    : l);
        }
        List<EstimateLine> estimateLines = resolved.stream().map(LoadEstimateService::line).toList();
        if (resolved.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_PACKAGING_MISSING, "No line of order "
                    + order.orderNumber() + " has an item with a size and weight; complete the item(s) and estimate"
                    + " again", missing.stream().map(LoadEstimateService::missingField).toList());
        }
        EstimateCartons.Built built = EstimateCartons.build(orderId.toString(), resolved);
        Set<String> fill = fillLines(order, fillOrderLineIds);
        List<CargoPackage> cartons = built.cartons().stream()
                .map(c -> fill.contains(c.sourceRef()) ? c.asFill() : c).toList();
        LoadPlanRequest request = new LoadPlanRequest(cartons, types, mode, built.kits(),
                KitDistribution.AUTO, false, null, SEED, budget, wallLimit);
        return new Prepared(warehouseId, batch == null ? null : batch.seq(), remaining,
                types.stream().map(VehicleSpec::typeId).toList(), mode, request, built, estimateLines,
                List.copyOf(missing), warnings);
    }

    /**
     * The batch to estimate: one of the order's signed schedule ({@code DELIVERY_BATCH_NOT_FOUND}), with nothing handed
     * over and the order not closed ({@code LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE}).
     */
    private DeliveryBatchEstimates.BatchToEstimate batchToEstimate(OrderSummary order, UUID batchId) {
        DeliveryBatchEstimates.BatchToEstimate batch = batches.batch(order.orderId(), batchId)
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_BATCH_NOT_FOUND, "Order "
                        + order.orderNumber() + " has no delivery batch " + batchId));
        if (!ESTIMABLE_BATCH.contains(batch.state())) {
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE, "Batch " + batch.seq()
                    + " of order " + order.orderNumber() + " is " + batch.state() + "; only a batch with nothing "
                    + "handed over and not closed is estimated");
        }
        return batch;
    }

    /** A batch's units per line, lines with none left out: all still to ship, since nothing of it was handed over. */
    private static Map<UUID, Integer> remaining(DeliveryBatchEstimates.BatchToEstimate batch) {
        Map<UUID, Integer> out = new HashMap<>();
        batch.unitsByOrderLine().forEach((line, units) -> {
            if (units != null && units > 0) {
                out.put(line, units);
            }
        });
        return out;
    }

    /**
     * The warehouse the estimate belongs to: the order's shipping warehouse - the one it was released to, or the one
     * Sales chose while it is CONFIRMED. Docs 09 §4.0 step 1 (owner answer RTM-ESTWH, 18/11: "chặn như docs, phải chọn
     * kho trước"): an order with none chosen yet is not estimated ({@code LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN}), unless
     * it may not be estimated at all ({@code LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE}). A warehouse the caller names must be
     * that one.
     */
    private UUID warehouseOf(OrderSummary order, UUID requested) {
        UUID shipping = shippingWarehouse(order);
        if (shipping == null) {
            // Of no warehouse yet, so of none the caller is limited to either (RTM-ESTWH still answers why): for such
            // a caller the refusals name neither the order nor its status. An unlimited caller is told which order of
            // the sources it is, or an estimate of several orders would not say which one to fix.
            String which = WarehouseScope.restriction().isPresent() ? "The order" : "Order " + order.orderNumber();
            if (!ESTIMABLE.contains(order.status())) {
                throw new BusinessException(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE, which + " is in no status an "
                        + "estimate is made for: from confirmation until everything shipped");
            }
            throw new BusinessException(ErrorCode.LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN, which + " has no shipping "
                    + "warehouse yet: choose it before estimating its load");
        }
        // BR-SEC-002: an order shipping from a warehouse the caller is not assigned to is refused on scope, before a
        // refusal below names it.
        WarehouseScope.requireWarehouse(shipping);
        if (requested != null && !requested.equals(shipping)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Order " + order.orderNumber()
                    + " ships from another warehouse", List.of(new FieldError("warehouseId",
                    "must be the order's shipping warehouse, or left out", "WarehouseMismatch")));
        }
        return shipping;
    }

    /**
     * Units still to ship per line: ordered, less what went out in shipments not returned, less what was closed out
     * of the order (#150). Lines with nothing left are absent: a PACK-EARLY order whose stock already shipped does
     * not put that stock back on the truck.
     */
    private static Map<UUID, Integer> remaining(OrderSummary order) {
        Map<UUID, OrderSummary.LineProgress> progress = new HashMap<>();
        if (order.lifecycle() != null) {
            order.lifecycle().lines().forEach(p -> progress.put(p.lineId(), p));
        }
        Map<UUID, Integer> out = new LinkedHashMap<>();
        for (OrderSummary.LineSummary line : order.lines()) {
            OrderSummary.LineProgress p = progress.get(line.lineId());
            int left = line.quantity() - (p == null ? 0 : p.shippedQuantity() + p.cancelledQuantity());
            if (left > 0) {
                out.put(line.lineId(), left);
            }
        }
        return out;
    }

    /**
     * The requested types in the order given (duplicates dropped), or every active type by code. A type the plan may
     * not use is refused rather than silently left out: the warehouse manager chose it. Each with as many vehicles as
     * {@code warehouseId} has AVAILABLE (BR-12, XR-1), or every warehouse together when there is none.
     */
    private List<VehicleSpec> vehicleSpecs(List<UUID> requested, UUID warehouseId) {
        List<VehicleTypeJpaEntity> rows = new ArrayList<>();
        if (requested == null || requested.isEmpty()) {
            vehicleTypes.findAll(Sort.by("code")).stream().filter(VehicleTypeJpaEntity::isActive).forEach(rows::add);
            if (rows.isEmpty()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "No vehicle type is in use",
                        List.of(new FieldError("vehicleTypeIds", "no active vehicle type to estimate with",
                                "VEHICLE_TYPE_INACTIVE")));
            }
        } else {
            for (UUID id : new LinkedHashSet<>(requested)) {
                VehicleTypeJpaEntity row = vehicleTypes.findById(id).orElseThrow(() -> new BusinessException(
                        ErrorCode.VEHICLE_TYPE_NOT_FOUND, "No vehicle type " + id));
                if (!row.isActive()) {
                    throw new BusinessException(ErrorCode.VEHICLE_TYPE_INACTIVE,
                            "Vehicle type " + row.getCode() + " is no longer in use");
                }
                rows.add(row);
            }
        }
        Map<UUID, Integer> fleet = availableVehicles.byType(warehouseId);
        return rows.stream().map(t -> spec(t, fleet.getOrDefault(t.getId(), 0))).toList();
    }

    private static VehicleSpec spec(VehicleTypeJpaEntity t, int available) {
        return new VehicleSpec(t.getId(), t.getCode(), VehicleKind.valueOf(t.getKind()), t.getInnerLengthMm(),
                t.getInnerWidthMm(), t.getInnerHeightMm(), t.getMaxPayloadKg(), available,
                t.getGussetMm(), t.getDoorWidthMm(), t.getDoorHeightMm());
    }

    /**
     * The carton fields that keep a line from being measured (LP2-3), empty when it can be: the resolver's list when it
     * found no level (all four when it named none: no carton at all), or the carton's own zero sizes or weight (nothing is defaulted, and the planner refuses a zero).
     * Only the fields really missing are named.
     */
    static List<String> missingFields(PackagingSpec spec) {
        if (!spec.resolved() || spec.carton() == null) {
            List<String> named = spec.missing() == null || spec.missing().fields() == null ? List.of()
                    : spec.missing().fields();
            return named.isEmpty() ? List.of("lengthCm", "widthCm", "heightCm", "weightKg") : List.copyOf(named);
        }
        PackagingSpec.CartonSpec c = spec.carton();
        List<String> out = new ArrayList<>();
        if (c.lengthMm() <= 0) {
            out.add("lengthCm");
        }
        if (c.widthMm() <= 0) {
            out.add("widthCm");
        }
        if (c.heightMm() <= 0) {
            out.add("heightCm");
        }
        if (c.weightKg() == null || c.weightKg().signum() <= 0) {
            out.add("weightKg");
        }
        return out;
    }

    /**
     * One blocked line in a 422, pointing at its inventory item (LP2-3): {@code field} is
     * {@code inventoryItems[<itemId>]}, so the screen links to the item, where its carton unit is declared; the message
     * names the SKU, the order line and the carton's empty fields (all four when it has no carton at all, see
     * {@link #missingFields}). Only the carton is measured (V20261215000100, kltn-docs 01 BR-03).
     */
    private static FieldError missingField(MissingLine line) {
        return new FieldError("inventoryItems[" + line.inventoryItemId() + "]", "SKU " + line.sku() + " (order line "
                + line.orderLineId() + ") has no " + String.join(", ", line.missingFields()) + " on its carton unit",
                "PackagingMissing");
    }

    /**
     * RTM-LPGROUP (19/11): the order lines ticked as filler cargo ("hàng chèn"), by the id an estimate carton carries as
     * its {@code sourceRef}. A line the order does not have is refused.
     */
    private static Set<String> fillLines(OrderSummary order, List<UUID> fillOrderLineIds) {
        if (fillOrderLineIds == null || fillOrderLineIds.isEmpty()) {
            return Set.of();
        }
        Set<UUID> lines = new HashSet<>();
        order.lines().forEach(l -> lines.add(l.lineId()));
        List<FieldError> problems = fillOrderLineIds.stream().filter(id -> !lines.contains(id))
                .map(id -> new FieldError(id.toString(), "not a line of this order", "FILL_LINE_UNKNOWN")).toList();
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Filler lines are lines of the order", problems);
        }
        Set<String> out = new HashSet<>();
        fillOrderLineIds.forEach(id -> out.add(id.toString()));
        return out;
    }

    /**
     * The stored line: the packaging of what it has left to ship, with as many cartons as it makes - one per allocated
     * LPN plus those of the rest (whose remainder carton, if any, is the line's).
     */
    private static EstimateLine line(EstimateCartons.Line l) {
        if (l.allocatedLpns().isEmpty()) {
            return line(l.orderLineId(), l.spec());
        }
        PackagingSpec spec = l.spec();
        PackagingSpec.CartonSpec c = spec.carton();
        PackagingSpec.PartialCarton rest = l.rest() == null ? null : l.rest().partialCarton();
        return new EstimateLine(l.orderLineId(), spec.sku(), spec.inventoryItemId(), spec.quantity(),
                spec.level().name(), spec.unitOfMeasure(), spec.factor(), l.cartons(),
                rest == null ? null : new Partial(rest.units(), rest.weightKg()),
                new Layout.Dims(c.lengthMm(), c.widthMm(), c.heightMm()), c.weightKg(), c.rotatable(),
                Math.max(1, spec.kitParts()));
    }

    /**
     * 09 §4.0 step 2, 07 BR-03: the LPN cartons allocated to each line and still on the shelf or staged (a live hold on
     * a carton), with the units each holds. A carton already picked is no longer held; its units count as the line's
     * remaining quantity does.
     *
     * @param onlyHolds a batch's holds, when a batch is estimated; null: every hold of the lines
     */
    private Map<UUID, Map<String, Integer>> allocatedCartons(List<OrderSummary.LineSummary> lines,
                                                             Set<UUID> onlyHolds) {
        List<UUID> ids = lines.stream().flatMap(l -> l.reservationIds().stream())
                .filter(id -> onlyHolds == null || onlyHolds.contains(id)).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, HoldView> holds = new HashMap<>();
        inventory.holds(ids).forEach(h -> holds.put(h.reservationId(), h));
        Map<UUID, Map<String, Integer>> out = new HashMap<>();
        for (OrderSummary.LineSummary line : lines) {
            Map<String, Integer> lpns = new LinkedHashMap<>();
            for (UUID id : line.reservationIds()) {
                HoldView h = onlyHolds == null || onlyHolds.contains(id) ? holds.get(id) : null;
                if (h != null && h.lpn() != null && h.status() == HoldView.Status.HELD) {
                    lpns.merge(h.lpn(), h.quantity(), Integer::sum);
                }
            }
            if (!lpns.isEmpty()) {
                out.put(line.lineId(), lpns);
            }
        }
        return out;
    }

    private static EstimateLine line(UUID lineId, PackagingSpec spec) {
        PackagingSpec.CartonSpec c = spec.carton();
        Partial partial = spec.partialCarton() == null ? null
                : new Partial(spec.partialCarton().units(), spec.partialCarton().weightKg());
        return new EstimateLine(lineId, spec.sku(), spec.inventoryItemId(), spec.quantity(),
                spec.level().name(), spec.unitOfMeasure(), spec.factor(), spec.totalCartons(), partial,
                new Layout.Dims(c.lengthMm(), c.widthMm(), c.heightMm()), c.weightKg(), c.rotatable(),
                Math.max(1, spec.kitParts()));
    }

    private EstimateMeta meta(LoadPlanResult result) {
        LoadPlanMeta m = result.meta();
        return new EstimateMeta(SEED, budget.toMillis(), m.algorithm(), m.setsTotal(), m.minVehicles(),
                m.budgetExhausted(), m.elapsedMillis(), m.bestFoundMillis(), result.placedCount(),
                result.unplaced().size(), m.kitBalance(), m.kitWarnings());
    }

    // ------------------------------------------------------------------ view

    private LoadEstimateView view(LoadEstimateJpaEntity row) {
        JsonNode layout = row.getLayout();
        return new LoadEstimateView(row.getId(), SourceType.valueOf(row.getSourceType()), row.getSourceId(),
                row.getWarehouseId(), row.getStatus(), SelectionMode.valueOf(row.getMode()),
                read(row.getVehicleTypeIds(), IDS), read(row.getLines(), LINES), read(row.getMissing(), MISSING),
                row.isIncomplete(), read(row.getWarnings(), WARNINGS), read(layout.get("vehicles"), VEHICLES),
                read(layout.get("unplaced"), UNPLACED),
                layout.hasNonNull("meta") ? json.convertValue(layout.get("meta"), EstimateMeta.class) : null,
                row.getCreatedAt(), row.getCreatedBy(), row.getDeliveryBatchId(), row.getDeliveryBatchSeq());
    }

    private <T> List<T> read(JsonNode node, TypeReference<List<T>> type) {
        return node == null || node.isNull() ? List.of() : json.convertValue(node, type);
    }
}
