package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DeliveryKey;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadPlanPreviewKind;
import com.stockflow.fulfillment.internal.domain.LoadPlanReleaseReason;
import com.stockflow.fulfillment.internal.domain.LoadPlanStatus;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.UnloadReasonCode;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitDistribution;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanMeta;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layouts;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.Placement;
import com.stockflow.fulfillment.internal.domain.loadplanning.PlacementValidator;
import com.stockflow.fulfillment.internal.domain.loadplanning.PlannedVehicle;
import com.stockflow.fulfillment.internal.domain.loadplanning.Orientation;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadUnloadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanPackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanPreviewJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.LoadPlanJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanNumbers;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanStore;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.warehouse.api.WarehouseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * See {@link LoadPlans}. Lock order: the plan's row, then the shipments' rows (id order) - a confirmation then writes
 * the shipments it splits per vehicle and the parcels that move to them (BR-56, {@link ShipmentsPerVehicle}) - then the
 * dispatch loads' rows (id order). The order-cancellation path ({@link #releaseShipment}) takes the plan's row before it touches a load or a
 * shipment, so it never crosses a confirmation or a reopening.
 *
 * <p>The planner runs synchronously inside the request. Its search is sized by
 * {@code stockflow.fulfillment.load-planning.solver-budget} (decision LP2-10, counted in work, so the same on any
 * machine) and capped in real time by {@code stockflow.fulfillment.load-planning.solver-wall-limit} (SOLVER-CAP,
 * 02/11): when the cap passes it returns the best plan found, and reports it ({@code solverMeta.budgetExhausted},
 * unplaced reason {@code SEARCH_CUT_OFF}).</p>
 */
@Service
@Transactional
class LoadPlanService implements LoadPlans, LoadPlanReleases {

    private static final Logger log = LoggerFactory.getLogger(LoadPlanService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Set<LoadStatus> LOADING = Set.of(LoadStatus.LOADING, LoadStatus.DISPATCHED,
            LoadStatus.COMPLETED);
    /** BR-14: reopening or cancelling the plan calls off its trips not loaded yet - assigned ones included (XR-2). */
    private static final Set<LoadStatus> CANCELLABLE = Set.of(LoadStatus.PLANNED, LoadStatus.ASSIGNED,
            LoadStatus.VEHICLE_BOOKED);

    private final LoadPlanJpaRepository plans;
    private final LoadPlanPackageJpaRepository members;
    private final com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository planVehicles;
    private final LoadPlanStore store;
    private final LoadPlanNumbers numbers;
    private final LoadPlanParcels parcels;
    private final PackageJpaRepository packages;
    private final ShipmentJpaRepository shipments;
    private final ShipmentLocks shipmentLocks;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final AvailableVehicles availableVehicles;
    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadStore loadStore;
    private final TripCodes tripCodes;
    private final WarehouseService warehouses;
    private final com.stockflow.identity.api.IdentityService identities;
    private final LoadPlanEstimateComparison estimates;
    private final com.stockflow.fulfillment.internal.repository.PickJpaRepository picks;
    /** What a parcel holds: a carton's pick line or a repack parcel's lines (4C-6). */
    private final com.stockflow.fulfillment.internal.repository.ParcelContents packageLines;
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository loadMembers;
    /** A labelled carton takes its SKU's corrected carton spec as it joins a plan (4C-6, 08 edge case). */
    private final CartonMeasures cartonMeasures;
    private final Clock clock;
    private RidingTogether ridingTogether;

    /** WF-05 redelivery review round 2 N2: setter-injected, so the constructor every test builds is unchanged. */
    @org.springframework.beans.factory.annotation.Autowired
    void ridingTogether(RidingTogether ridingTogether) {
        this.ridingTogether = ridingTogether;
    }
    private final Duration budget;
    private final Duration wallLimit;
    /** The short read transaction before the search (SCRUM-496, SOLVER-TX). */
    private final TransactionTemplate reads;
    /** The short write transaction after the search. */
    private final TransactionTemplate writes;
    /** XEP-THU: the trial step of a preview - read-write, because planning refreshes carton specs, but always rolled back. */
    private final TransactionTemplate trial;
    /** The search. A seam for the tests: they check no transaction is open while it runs. */
    private Function<LoadPlanRequest, LoadPlanResult> solver = new LoadPlanner()::plan;

    @SuppressWarnings("java:S107")
    LoadPlanService(LoadPlanJpaRepository plans, LoadPlanPackageJpaRepository members,
                    com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository planVehicles,
                    LoadPlanStore store,
                    LoadPlanNumbers numbers, LoadPlanParcels parcels, PackageJpaRepository packages,
                    ShipmentJpaRepository shipments, ShipmentLocks shipmentLocks,
                    VehicleTypeJpaRepository vehicleTypes, AvailableVehicles availableVehicles,
                    DispatchLoadJpaRepository loads, DispatchLoadStore loadStore, TripCodes tripCodes, WarehouseService warehouses,
                    com.stockflow.identity.api.IdentityService identities, LoadPlanEstimateComparison estimates,
                    com.stockflow.fulfillment.internal.repository.PickJpaRepository picks,
                    com.stockflow.fulfillment.internal.repository.ParcelContents packageLines,
                    com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository loadMembers,
                    CartonMeasures cartonMeasures, Clock clock,
                    @Value("${stockflow.fulfillment.load-planning.solver-budget:PT5S}") Duration budget,
                    @Value("${stockflow.fulfillment.load-planning.solver-wall-limit:PT12S}") Duration wallLimit,
                    PlatformTransactionManager transactionManager) {
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(transactionManager);
        this.trial = new TransactionTemplate(transactionManager);
        this.plans = plans;
        this.members = members;
        this.planVehicles = planVehicles;
        this.store = store;
        this.numbers = numbers;
        this.parcels = parcels;
        this.packages = packages;
        this.shipments = shipments;
        this.shipmentLocks = shipmentLocks;
        this.vehicleTypes = vehicleTypes;
        this.availableVehicles = availableVehicles;
        this.loads = loads;
        this.loadStore = loadStore;
        this.tripCodes = tripCodes;
        this.warehouses = warehouses;
        this.identities = identities;
        this.estimates = estimates;
        this.picks = picks;
        this.packageLines = packageLines;
        this.loadMembers = loadMembers;
        this.cartonMeasures = cartonMeasures;
        this.clock = clock;
        this.budget = budget;
        this.wallLimit = wallLimit == null ? LoadPlanRequest.DEFAULT_WALL_LIMIT : wallLimit;
    }

    private ShipmentsPerVehicle perVehicle;

    /**
     * BR-56: the split of a confirmed plan's shipments per vehicle. Setter-injected, as {@link #ridingTogether}, so the
     * constructor every test builds is unchanged; never optional in the application.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void shipmentsPerVehicle(ShipmentsPerVehicle perVehicle) {
        this.perVehicle = perVehicle;
    }

    private ShipmentsPerVehicle perVehicle() {
        return Objects.requireNonNull(perVehicle, "the split of shipments per vehicle is not wired");
    }

    /**
     * VC-13: the consolidation switch, read when a plan is created. Setter-injected, as {@link #ridingTogether}, so the
     * constructor every test builds is unchanged; never optional in the application.
     */
    @org.springframework.beans.factory.annotation.Autowired
    void consolidationSettings(ConsolidationSettings consolidationSettings) {
        this.consolidationSettings = consolidationSettings;
    }

    private ConsolidationSettings consolidationSettings;

    /** XEP-THU: the stored previews, setter-injected as the two above so the constructor every test builds is unchanged. */
    @org.springframework.beans.factory.annotation.Autowired
    void previewStore(LoadPlanPreviewStore previewStore) {
        this.previewStore = previewStore;
    }

    private LoadPlanPreviewStore previewStore;

    /** For the tests: the search to run in place of the planner. */
    void solveWith(Function<LoadPlanRequest, LoadPlanResult> search) {
        this.solver = search;
    }

    // ------------------------------------------------------------------ candidates (09 §4.2 step 1, LP-5, LP2-1)

    @Override
    @Transactional(readOnly = true)
    public List<CandidateShipment> candidates(UUID warehouseId, UUID loadPlanId, String sourceType) {
        Objects.requireNonNull(warehouseId, "warehouseId");
        WarehouseScope.requireWarehouse(warehouseId);
        source(sourceType);
        List<ShipmentJpaEntity> waiting = shipments.findAll(Specification.allOf(List.of(
                Specs.eq("warehouseId", warehouseId), Specs.eq("status", ShipmentStatus.READY_TO_DISPATCH))),
                Sort.by("readyAt", "id"));
        if (waiting.isEmpty()) {
            return List.of();
        }
        List<PackageJpaEntity> sealed = packages.findByShipmentIdIn(waiting.stream().map(ShipmentJpaEntity::getId)
                .toList()).stream().filter(p -> p.getStatus().ships()).toList();
        Set<UUID> heldElsewhere = heldElsewhereOrAwaitingUnload(sealed, loadPlanId);
        Map<UUID, LoadPlanParcels.Parcel> described = parcels.describe(sealed);
        Map<UUID, OrderSummary> orders = parcels.ordersOf(waiting);
        Map<UUID, String> customerNames = parcels.customerNamesOf(orders.values());
        Map<UUID, List<UUID>> together = ridingTogether == null ? Map.of() : ridingTogether.partnersOf(waiting);
        DeliveryKey planKey = loadPlanId == null ? null : singleKeyOf(loadPlanId);
        List<CandidateShipment> out = new ArrayList<>();
        for (ShipmentJpaEntity s : waiting) {
            List<LoadPlanParcels.Parcel> mine = described.values().stream()
                    .filter(p -> s.getId().equals(p.row().getShipmentId())).toList();
            List<LoadPlanParcels.Parcel> free = mine.stream().filter(p -> !heldElsewhere.contains(p.packageId()))
                    .sorted(Comparator.comparingInt(p -> p.row().getPackageNo())).toList();
            if (free.isEmpty() || free.size() < mine.size()) {
                continue;   // LP-5: a shipment partly held by another plan is not a candidate (review of #162)
            }
            BigDecimal weight = BigDecimal.ZERO;
            long volume = 0;
            for (LoadPlanParcels.Parcel p : free) {
                if (p.carton() != null) {
                    weight = weight.add(p.carton().weightKg());
                    volume += (long) p.carton().lengthMm() * p.carton().widthMm() * p.carton().heightMm();
                }
            }
            OrderSummary order = orders.get(s.getOrderId());
            DeliveryKey key = deliveryKey(order);
            if (planKey != null && !planKey.equals(key)) {
                continue;   // VC-13: the plan was created with consolidation off and holds another key's goods
            }
            OrderSummary.AddressSummary address = order == null ? null : order.shippingAddress();
            out.add(new CandidateShipment(s.getId(), s.getCode(), s.getOrderId(),
                    order == null ? null : order.orderNumber(), allowsPartial(order), s.getReadyAt(), free.size(),
                    mine.size() - free.size(), weight, volume,
                    free.stream().map(p -> parcelView(p, null, null)).toList(), LoadPlan.SOURCE_ORDER,
                    order == null ? null : customerNames.get(order.customerId()),
                    address == null ? null : address.provinceName(),
                    together.getOrDefault(s.getId(), List.of()), order == null ? null : order.customerId(),
                    key == null ? null : key.value(), address == null ? null
                            : DeliveryKey.addressLine(address.line1(), address.line2(), address.wardName(),
                            address.provinceName())));
        }
        return out;
    }

    /**
     * VC-13: the one delivery key a plan created with consolidation off holds, or null - for a plan that may combine
     * keys, holds no shipment yet, or is not the caller's (the candidates are then unfiltered, as without a plan).
     */
    private DeliveryKey singleKeyOf(UUID loadPlanId) {
        LoadPlanJpaEntity header = plans.findById(loadPlanId).orElse(null);
        if (header == null || header.isConsolidationAllowed() || !WarehouseScope.restriction()
                .map(allowed -> allowed.ids().contains(header.getWarehouseId())).orElse(true)) {
            return null;
        }
        Set<UUID> held = members.findByLoadPlanIdOrderByAddedAtAscIdAsc(loadPlanId).stream()
                .filter(LoadPlanPackageJpaEntity::isActive).map(LoadPlanPackageJpaEntity::getShipmentId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (held.isEmpty()) {
            return null;
        }
        List<ShipmentJpaEntity> rows = shipments.findAllById(held);
        Map<UUID, OrderSummary> orders = parcels.ordersOf(rows);
        return rows.stream().findFirst().map(s -> deliveryKey(orders.get(s.getOrderId()))).orElse(null);
    }

    /**
     * VC-13, O-15: the customer and the shipping address snapshot of the order the shipment is of - the order's own,
     * which every shipment of it shares. Null for an order not found; an order with no address still has a key (its
     * customer alone).
     */
    static DeliveryKey deliveryKey(OrderSummary order) {
        if (order == null) {
            return null;
        }
        OrderSummary.AddressSummary a = order.shippingAddress();
        return a == null ? DeliveryKey.of(order.customerId(), null, null, null, null)
                : DeliveryKey.of(order.customerId(), a.wardCode(), a.provinceCode(), a.line1(), a.line2());
    }

    /**
     * The parcels another live plan holds (BR-09), and those still to be scanned off a vehicle that was called off
     * (UNLOAD-DESIGN point 4): a shipment with one of them is not offered, whole or not at all (LP-5).
     */
    private Set<UUID> heldElsewhereOrAwaitingUnload(List<PackageJpaEntity> sealed, UUID loadPlanId) {
        List<UUID> ids = sealed.stream().map(PackageJpaEntity::getId).toList();
        List<LoadPlanPackageJpaEntity> held = members.findByPackageIdInAndActiveTrue(ids);
        Set<UUID> out = held.stream().filter(m -> !m.getLoadPlanId().equals(loadPlanId))
                .map(LoadPlanPackageJpaEntity::getPackageId).collect(Collectors.toCollection(HashSet::new));
        Set<UUID> heldHere = held.stream().filter(m -> m.getLoadPlanId().equals(loadPlanId))
                .map(LoadPlanPackageJpaEntity::getPackageId).collect(Collectors.toSet());
        loadStore.pendingUnloadLoads(ids).keySet().stream().filter(id -> !heldHere.contains(id)).forEach(out::add);
        return out;
    }

    /**
     * UNLOAD-DESIGN point 4: a parcel still to be scanned off a vehicle that was called off is not claimed by a plan
     * (one this plan already holds is not a claim). 409 {@code PACKAGE_UNLOAD_PENDING} naming each parcel.
     */
    private void requireNotAwaitingUnload(String of, List<PackageJpaEntity> sealed, UUID planId) {
        Map<UUID, UUID> pending = loadStore.pendingUnloadLoads(sealed.stream().map(PackageJpaEntity::getId).toList());
        if (pending.isEmpty()) {
            return;
        }
        Set<UUID> heldHere = members.findByPackageIdInAndActiveTrue(pending.keySet()).stream()
                .filter(m -> m.getLoadPlanId().equals(planId)).map(LoadPlanPackageJpaEntity::getPackageId)
                .collect(Collectors.toSet());
        List<String> labels = sealed.stream().filter(p -> pending.containsKey(p.getId()) && !heldHere.contains(p.getId()))
                .map(PackageJpaEntity::getLabelCode).sorted().toList();
        if (!labels.isEmpty()) {
            throw new BusinessException(ErrorCode.PACKAGE_UNLOAD_PENDING, ("%s has package(s) %s still on a vehicle that "
                    + "was called off: scan them off first (09 BR-14)").formatted(of, String.join(", ", labels)),
                    labels.stream().map(l -> FieldError.of("packageCode", l)).toList());
        }
    }

    /**
     * The plan's source: customer orders only. Transfers between warehouses were removed (a Production Order delivers
     * straight to the warehouse that ships, kltn-docs 17), so {@code ORDER} is the one value; absent means it.
     */
    private static String source(String raw) {
        if (raw == null || raw.isBlank()) {
            return LoadPlan.SOURCE_ORDER;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!LoadPlan.SOURCE_ORDER.equals(value)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid source type",
                    List.of(new FieldError("sourceType", "ORDER", "LOAD_PLAN_SOURCE_INVALID")));
        }
        return value;
    }

    // ------------------------------------------------------------------ the plan

    @Override
    public PlanDetail create(CreatePlan request, CurrentUser actor) {
        Objects.requireNonNull(request.requestId(), "requestId");
        numbers.lockRequest(request.requestId());
        var replay = plans.findByRequestId(request.requestId());
        if (replay.isPresent()) {
            LoadPlanJpaEntity header = replay.get();
            WarehouseScope.requireWarehouse(header.getWarehouseId());
            if (!header.getWarehouseId().equals(request.warehouseId())) {
                throw new BusinessException(ErrorCode.CONFLICT, "That request id created another load plan");
            }
            return detail(header, store.load(header));
        }
        WarehouseScope.requireWarehouse(request.warehouseId());
        warehouses.findWarehouse(request.warehouseId())
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        String sourceType = source(request.sourceType());
        Instant now = clock.instant();
        // VC-13: the switch as it stands now, kept on the plan for its life (a later switch moves nothing planned).
        LoadPlan plan = LoadPlan.draft(Identifiers.newId(), numbers.next(LocalDate.ofInstant(now, BUSINESS_ZONE)),
                request.requestId(), request.warehouseId(), mode(request.selectionMode()), request.note(), sourceType,
                consolidationSettings.allowed());
        boolean withInputs = request.shipmentIds() != null && !request.shipmentIds().isEmpty()
                || request.vehicleTypeIds() != null && !request.vehicleTypeIds().isEmpty();
        if (withInputs) {
            lockPicksOf(request.shipmentIds());
            applyInputs(plan, request.shipmentIds(), request.vehicleTypeIds(), null, request.fillOrderLineIds(),
                    actor.userId(), now);
        } else if (request.fillOrderLineIds() != null && !request.fillOrderLineIds().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Filler cargo is chosen among the plan's shipments",
                    List.of(new FieldError("fillOrderLineIds", "needs the shipments they belong to",
                            "LOAD_PLAN_FILL_LINE_UNKNOWN")));
        }
        LoadPlanJpaEntity header = claim(() -> store.insert(plan, now));
        log.info("Load plan {} created at warehouse {}: {} package(s)", plan.code(), plan.warehouseId(),
                plan.activePackageIds().size());
        return detail(header, plan);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PlanRow> list(UUID warehouseId, String status, String search, int page, int size) {
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        List<Specification<LoadPlanJpaEntity>> filters = new ArrayList<>();
        filters.add(WarehouseScope.warehousesIn("warehouseId"));
        if (warehouseId != null) {
            filters.add(Specs.eq("warehouseId", warehouseId));
        }
        if (status != null && !status.isBlank()) {
            filters.add(Specs.eq("status", status(status)));
        }
        if (search != null && !search.isBlank()) {
            filters.add(Specs.contains("code", search.trim()));
        }
        var found = plans.findAll(Specification.allOf(filters),
                Pages.of(page, size, com.stockflow.common.persistence.SortWhitelist.updatedFirst()));
        Map<UUID, com.stockflow.warehouse.api.WarehouseView> warehouseById = warehouses.findWarehouses(
                found.getContent().stream().map(LoadPlanJpaEntity::getWarehouseId).collect(Collectors.toSet()));
        return Pages.toResponse(found, header -> {
            var warehouse = warehouseById.get(header.getWarehouseId());
            List<LoadPlanPackageJpaEntity> held = members.findByLoadPlanIdOrderByAddedAtAscIdAsc(header.getId())
                    .stream().filter(LoadPlanPackageJpaEntity::isActive).toList();
            long shipmentCount = held.stream().map(LoadPlanPackageJpaEntity::getShipmentId).distinct().count();
            long unplaced = held.stream().filter(m -> m.getUnplacedReason() != null).count();
            long vehicleCount = planVehicles.findByLoadPlanIdOrderBySeqAscCreatedAtAsc(header.getId()).stream()
                    .filter(com.stockflow.fulfillment.internal.entity.LoadPlanVehicleJpaEntity::isActive).count();
            return new PlanRow(header.getId(), header.getCode(), header.getWarehouseId(), header.getStatus().name(),
                    header.getSelectionMode().name(), (int) shipmentCount, held.size(), (int) vehicleCount,
                    (int) unplaced, header.getCreatedAt(), header.getCalculatedAt(), header.getConfirmedAt(),
                    header.getVersion(), header.getSourceType(), warehouse == null ? null : warehouse.prefix(),
                    warehouse == null ? null : warehouse.name());
        });
    }

    @Override
    @Transactional(readOnly = true)
    public PlanDetail get(UUID loadPlanId) {
        LoadPlanJpaEntity header = read(loadPlanId);
        return detail(header, store.load(header));
    }

    @Override
    public PlanDetail setInputs(UUID loadPlanId, Inputs inputs, CurrentUser actor) {
        lockPicksOf(inputs.shipmentIds());
        LoadPlanJpaEntity header = lock(loadPlanId, inputs.expectedVersion());
        LoadPlan plan = store.load(header);
        Instant now = clock.instant();
        applyInputs(plan, inputs.shipmentIds(), inputs.vehicleTypeIds(), inputs.selectionMode(),
                inputs.fillOrderLineIds(), actor.userId(), now);
        return saved(plan, header, now);
    }

    @Override
    public PlanDetail removeShipment(UUID loadPlanId, UUID shipmentId, Long expectedVersion, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        Instant now = clock.instant();
        Set<UUID> released = plan.removeShipment(shipmentId, now);
        plan.refreshUsage(cartons(parcels.of(plan.placedPackageIds())));
        log.info("Load plan {}: shipment {} taken out ({} package(s)); vehicle(s) {} to recalculate", plan.code(),
                shipmentId, released.size(), plan.activeVehicles().stream().filter(LoadPlan.Vehicle::needsRecalculation)
                        .map(LoadPlan.Vehicle::seq).toList());
        return saved(plan, header, now);
    }

    /**
     * The orders' fulfilment tasks, locked before the plan (id order of the orders): the lock the order-cancellation
     * listener takes first. A cancellation running meanwhile then either finishes before the parcels are claimed (the
     * shipment is CANCELLED: 409) or starts after the claim committed (it sees the plan and releases the parcels before
     * voiding them) - never between, where its void would hit tg_package_in_load_plan.
     */
    private void lockPicksOf(List<UUID> shipmentIds) {
        if (shipmentIds == null || shipmentIds.isEmpty()) {
            return;
        }
        shipmentLocks.ordersOf(new LinkedHashSet<>(shipmentIds)).stream().sorted()
                .forEach(orderId -> picks.lockAllByOrderId(orderId));
    }

    /**
     * Whole shipments (LP-5) of this warehouse's full truckloads waiting for dispatch, with their free parcels; the
     * filler cargo, ticked by order line (RTM-LPGROUP; null keeps the plan's), is every parcel of those lines. A plan
     * created with consolidation off takes one delivery key only (VC-13, {@link LoadPlan#requireOneDeliveryKey}),
     * checked under the shipments' locks before any parcel is claimed.
     */
    private void applyInputs(LoadPlan plan, List<UUID> shipmentIds, List<UUID> typeIds, String selectionMode,
                             List<UUID> fillOrderLineIds, UUID by, Instant at) {
        Set<UUID> wanted = new LinkedHashSet<>(shipmentIds == null ? List.of() : shipmentIds);
        Map<UUID, ShipmentJpaEntity> rows = shipmentLocks.lock(wanted).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, UUID> chosen = new LinkedHashMap<>();
        List<PackageJpaEntity> taken = new ArrayList<>();
        for (UUID id : wanted) {
            ShipmentJpaEntity s = rows.get(id);
            // BR-SEC-002: a shipment of a warehouse the caller is not assigned to is answered as unknown, before its
            // code or status is named by a refusal below.
            if (s == null || !WarehouseScope.restriction()
                    .map(allowed -> allowed.ids().contains(s.getWarehouseId())).orElse(true)) {
                throw new BusinessException(ErrorCode.SHIPMENT_NOT_FOUND, "No shipment " + id);
            }
            if (s.getStatus() != ShipmentStatus.READY_TO_DISPATCH) {
                throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s; only one waiting "
                        + "for dispatch is planned").formatted(s.getCode(), s.getStatus()));
            }
            if (!s.getWarehouseId().equals(plan.warehouseId())) {
                throw new BusinessException(ErrorCode.SHIPMENT_NOT_FOR_LOAD, ("Shipment %s leaves from another "
                        + "warehouse than this plan's").formatted(s.getCode()));
            }
            List<PackageJpaEntity> sealed = packages.findByShipmentIdOrderByPackageNoAsc(id).stream()
                    .filter(p -> p.getStatus().ships()).toList();
            Map<UUID, UUID> elsewhere = new HashMap<>();
            members.findByPackageIdInAndActiveTrue(sealed.stream().map(PackageJpaEntity::getId).toList())
                    .forEach(m -> {
                        if (!m.getLoadPlanId().equals(plan.id())) {
                            elsewhere.put(m.getPackageId(), m.getLoadPlanId());
                        }
                    });
            List<PackageJpaEntity> free = sealed.stream().filter(p -> !elsewhere.containsKey(p.getId())).toList();
            // LP-5, review of #162: whole shipments - one with a parcel held by another plan (its left-behind parcels
            // wait for that plan's first vehicle to start loading, when they split off) is not planned here.
            if (free.isEmpty() || !elsewhere.isEmpty()) {
                String held = elsewhere.values().stream().distinct().map(planId -> plans.findById(planId)
                        .map(LoadPlanJpaEntity::getCode).orElse("?")).sorted().collect(Collectors.joining(", "));
                throw new BusinessException(ErrorCode.LOAD_PLAN_PACKAGE_TAKEN, ("Shipment %s has no package free to "
                        + "plan: held by load plan %s (09 BR-09)").formatted(s.getCode(),
                        held.isEmpty() ? "-" : held));
            }
            requireNotAwaitingUnload("Shipment " + s.getCode(), free, plan.id());
            free.forEach(p -> chosen.put(p.getId(), id));
            taken.addAll(free);
        }
        if (!plan.consolidationAllowed()) {
            Map<UUID, OrderSummary> orders = parcels.ordersOf(wanted.stream().map(rows::get).toList());
            Map<UUID, DeliveryKey> keys = new LinkedHashMap<>();
            wanted.forEach(id -> keys.put(id, Objects.requireNonNullElseGet(
                    deliveryKey(orders.get(rows.get(id).getOrderId())),
                    () -> new DeliveryKey("order:" + rows.get(id).getOrderId()))));
            plan.requireOneDeliveryKey(keys);
        }
        // 08 edge case: a carton spec corrected after the check applies when the vehicle is planned. Under the tasks'
        // and shipments' locks, before the plan holds the cartons (from then tg_package_in_load_plan freezes them).
        cartonMeasures.refreshForPlanning(taken);
        Map<UUID, LoadPlanParcels.Parcel> described = parcels.describe(taken);
        LoadPlanParcels.requireMeasured(described.values());
        List<UUID> types = typeIds == null ? plan.vehicleTypeIds() : typeIds;
        requireUsableTypes(types);
        plan.setInputs(chosen, types, selectionMode == null ? null : mode(selectionMode),
                fillPackages(fillOrderLineIds, described.values()), by, at);
    }

    /**
     * The parcels of the order lines ticked as filler (null: none ticked now, the plan keeps its own). A line no parcel
     * of the plan holds is refused: the dispatcher ticks among the plan's own cargo.
     */
    private static Set<UUID> fillPackages(List<UUID> fillOrderLineIds, Collection<LoadPlanParcels.Parcel> parcels) {
        if (fillOrderLineIds == null) {
            return null;
        }
        Set<UUID> wanted = new LinkedHashSet<>(fillOrderLineIds);
        Set<UUID> out = new LinkedHashSet<>();
        Set<UUID> seen = new HashSet<>();
        for (LoadPlanParcels.Parcel p : parcels) {
            if (p.orderLineId() != null && wanted.contains(p.orderLineId())) {
                out.add(p.packageId());
                seen.add(p.orderLineId());
            }
        }
        List<FieldError> problems = wanted.stream().filter(id -> !seen.contains(id))
                .map(id -> new FieldError(id.toString(), "no package of the plan holds this order line",
                        "LOAD_PLAN_FILL_LINE_UNKNOWN")).toList();
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Filler cargo is ticked among the plan's order "
                    + "lines", problems);
        }
        return out;
    }

    private List<VehicleTypeJpaEntity> requireUsableTypes(Collection<UUID> typeIds) {
        Set<UUID> ids = new LinkedHashSet<>(typeIds);
        Map<UUID, VehicleTypeJpaEntity> found = vehicleTypes.findAllById(ids).stream()
                .collect(Collectors.toMap(VehicleTypeJpaEntity::getId, Function.identity()));
        List<VehicleTypeJpaEntity> out = new ArrayList<>();
        for (UUID id : ids) {
            VehicleTypeJpaEntity t = found.get(id);
            if (t == null) {
                throw new BusinessException(ErrorCode.VEHICLE_TYPE_NOT_FOUND, "No vehicle type " + id);
            }
            if (!t.isActive()) {
                throw new BusinessException(ErrorCode.VEHICLE_TYPE_INACTIVE,
                        "Vehicle type %s is no longer in use".formatted(t.getCode()));
            }
            out.add(t);
        }
        return out;
    }

    // ------------------------------------------------------------------ calculation (09 §4.2 step 2)

    /**
     * What the read step hands the search, and the write step needs after it. {@code held}: the plan's parcels as the
     * read step described them - what a preview shows (sizes, labels), exactly as the search saw them.
     */
    private record Calculation(LoadPlanRequest request, Map<UUID, VehicleSpec> specs,
                               Map<UUID, CargoPackage> cartons, Map<UUID, LoadPlanParcels.Parcel> held) { }

    /**
     * SCRUM-496, SOLVER-TX: the search runs with no transaction, so it holds no row lock and no connection for the
     * seconds it takes. The inputs are read in a short read transaction; the search runs outside any; a short write
     * transaction then takes the plan's row lock and checks the version the calculation was asked on again - the
     * existing optimistic check, with its error - before it writes the result. A change made to the plan meanwhile
     * fails the write ({@code OPTIMISTIC_LOCK}), and nothing of the calculation is stored.
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlanDetail calculate(UUID loadPlanId, Long expectedVersion, CurrentUser actor) {
        Calculation in = reads.execute(status -> calculationInputs(loadPlanId, expectedVersion));
        LoadPlanResult result = solver.apply(in.request());
        return writes.execute(status -> {
            LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
            LoadPlan plan = store.load(header);
            Instant now = clock.instant();
            plan.applyCalculation(result, in.specs(), Identifiers::newId, actor.userId(), now, in.cartons());
            header.setSolverMeta(meta(result.meta()));
            log.info("Load plan {} calculated: {} vehicle(s), {} placed, {} unplaced in {} ms{}", plan.code(),
                    result.vehicles().size(), result.placedCount(), result.unplaced().size(),
                    result.meta().elapsedMillis(), result.meta().budgetExhausted() ? " (budget exhausted)" : "");
            return saved(plan, header, now);
        });
    }

    private Calculation calculationInputs(UUID loadPlanId, Long expectedVersion) {
        LoadPlanJpaEntity header = read(loadPlanId);
        requireVersion(header, expectedVersion);
        return calculationOf(store.load(header));
    }

    /** The calculation's status check, shared by the direct path and the preview (XEP-THU). */
    private static void requireCalculable(LoadPlan plan) {
        if (plan.status() != LoadPlanStatus.DRAFT && plan.status() != LoadPlanStatus.PLANNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_PLAN_TRANSITION,
                    "Load plan %s is %s and cannot be calculated".formatted(plan.code(), plan.status()));
        }
    }

    /** The search's request for the plan as it is: what {@link #calculate} and a whole-plan preview both solve. */
    private Calculation calculationOf(LoadPlan plan) {
        requireCalculable(plan);
        if (plan.activePackageIds().isEmpty() || plan.vehicleTypeIds().isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_PLAN_EMPTY,
                    "Load plan %s needs at least one shipment and one vehicle type".formatted(plan.code()));
        }
        Map<UUID, LoadPlanParcels.Parcel> held = parcels.of(plan.activePackageIds());
        LoadPlanParcels.requireMeasured(held.values());
        Map<UUID, VehicleSpec> specs = new LinkedHashMap<>();
        // BR-12 (XR-1): as many vehicles of a type as the plan's warehouse has AVAILABLE.
        Map<UUID, Integer> fleet = availableVehicles.byType(plan.warehouseId());
        for (VehicleTypeJpaEntity t : requireUsableTypes(plan.vehicleTypeIds())) {
            specs.put(t.getId(), spec(t, fleet.getOrDefault(t.getId(), 0)));
        }
        Map<UUID, CargoPackage> cartons = cartons(held);
        // 09 §3: the main / filler split is read by PRIORITY_FILL only (the plan has no filler under another mode).
        Set<UUID> fill = plan.fillPackageIds();
        List<CargoPackage> offered = cartons.values().stream()
                .map(c -> fill.contains(UUID.fromString(c.ref())) ? c.asFill() : c).toList();
        LoadPlanRequest request = new LoadPlanRequest(offered, List.copyOf(specs.values()),
                plan.mode(), List.of(), KitDistribution.AUTO, false, null, 0L, budget, wallLimit);
        return new Calculation(request, specs, cartons, held);
    }

    /** As {@link #calculate}: read, search with no transaction, write after the version check. */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlanDetail recalculateVehicle(UUID loadPlanId, int seq, Long expectedVersion, List<UUID> addPackageIds,
                                        CurrentUser actor) {
        Calculation in = reads.execute(status -> vehicleInputs(loadPlanId, seq, expectedVersion, addPackageIds));
        LoadPlanResult result = solver.apply(in.request());
        return writes.execute(status -> {
            LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
            LoadPlan plan = store.load(header);
            Instant now = clock.instant();
            plan.applyVehicleRecalculation(seq, result, in.cartons(), now);
            log.info("Load plan {} vehicle {} recalculated: {} placed, {} unplaced", plan.code(), seq,
                    result.placedCount(), result.unplaced().size());
            return saved(plan, header, now);
        });
    }

    private Calculation vehicleInputs(UUID loadPlanId, int seq, Long expectedVersion, List<UUID> addPackageIds) {
        LoadPlanJpaEntity header = read(loadPlanId);
        requireVersion(header, expectedVersion);
        return vehicleOf(store.load(header), seq, addPackageIds);
    }

    /** The search's request for one vehicle of the plan as it is: what {@link #recalculateVehicle} and its preview solve. */
    private Calculation vehicleOf(LoadPlan plan, int seq, List<UUID> addPackageIds) {
        if (plan.status() != LoadPlanStatus.PLANNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_PLAN_TRANSITION,
                    "Load plan %s is %s; only a PLANNED plan recalculates a vehicle".formatted(plan.code(),
                            plan.status()));
        }
        LoadPlan.Vehicle vehicle = plan.requireVehicle(seq);
        Set<UUID> tray = plan.unplacedPackageIds();
        Set<UUID> given = new LinkedHashSet<>();
        vehicle.placements().forEach(p -> given.add(p.packageId()));
        List<FieldError> problems = new ArrayList<>();
        for (UUID id : addPackageIds == null ? List.<UUID>of() : addPackageIds) {
            if (!tray.contains(id)) {
                problems.add(new FieldError(id.toString(), "not on the plan's tray", "LOAD_PLAN_PACKAGE_NOT_ON_TRAY"));
            }
            given.add(id);
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Only packages left unplaced can be added",
                    problems);
        }
        Map<UUID, LoadPlanParcels.Parcel> all = parcels.of(plan.activePackageIds());
        Map<UUID, CargoPackage> cartons = cartons(all);
        List<CargoPackage> offered = given.stream().map(cartons::get).toList();
        LoadPlanRequest request = new LoadPlanRequest(offered, List.of(vehicle.spec()), SelectionMode.SINGLE_TYPE,
                List.of(), KitDistribution.AUTO, false, null, 0L, budget, wallLimit);
        return new Calculation(request, Map.of(), cartons, all);
    }

    // ------------------------------------------------------------------ previews: "tính thử rồi mới lưu" (XEP-THU)

    /**
     * What a preview's first step hands on: the search's request, and the plan exactly as that step left it - with the
     * new inputs applied, for a preview with inputs - which the write step copies and applies the answer to.
     */
    private record PreviewBasis(Calculation calculation, LoadPlan.Snapshot snapshot) { }

    /**
     * XEP-THU: as {@link #calculate} - a first step, the search with no transaction, a short write step - but the answer
     * is stored as a preview and the plan is not written: no {@code store.save}, no row lock on the plan, so its version,
     * vehicles, members and carton measures are exactly as they were.
     *
     * <p>The first step is read-write and always rolled back: with inputs it runs the very checks and writes of
     * {@link #applyInputs} (the carton specs corrected for planning are flushed there), and rolling back takes them
     * away - nothing is claimed, nothing is re-measured. The write step checks the version again (a change made during
     * the search is 409 {@code OPTIMISTIC_LOCK}, nothing stored), applies the answer to a copy of the plan the first
     * step left, and keeps it with the version it was calculated on. A preview with inputs is acceptable only while
     * the plan stays at that version, so nothing it shows can have gone out of date unnoticed.</p>
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Preview previewCalculation(UUID loadPlanId, Long expectedVersion, Inputs inputsOrNull, CurrentUser actor) {
        PreviewBasis basis = trial.execute(status -> {
            status.setRollbackOnly();
            return planPreviewBasis(loadPlanId, expectedVersion, inputsOrNull, actor);
        });
        Calculation in = basis.calculation();
        LoadPlanResult result = solver.apply(in.request());
        LoadPlanPreviewKind kind = inputsOrNull == null ? LoadPlanPreviewKind.PLAN : LoadPlanPreviewKind.PLAN_WITH_INPUTS;
        return writes.execute(status -> {
            LoadPlanJpaEntity header = read(loadPlanId);
            requireVersion(header, expectedVersion);
            Instant now = clock.instant();
            LoadPlan copy = LoadPlan.restore(basis.snapshot());
            copy.applyCalculation(result, in.specs(), Identifiers::newId, actor.userId(), now, in.cartons());
            LoadPlanPreviewStore.StoredInputs storedInputs = inputsOrNull == null ? null
                    : new LoadPlanPreviewStore.StoredInputs(inputsOrNull.shipmentIds(), inputsOrNull.vehicleTypeIds(),
                            inputsOrNull.selectionMode(), inputsOrNull.fillOrderLineIds());
            LoadPlanPreviewJpaEntity row = previewStore.replace(Identifiers.newId(), loadPlanId, kind, null,
                    header.getVersion(), storedInputs,
                    new LoadPlanPreviewStore.StoredPreview(result, in.specs(), null, null), actor.userId(), now);
            log.info("Load plan {} preview {} ({}) calculated on version {}: {} vehicle(s), {} placed, {} unplaced in "
                    + "{} ms{}", copy.code(), row.getId(), kind, header.getVersion(), result.vehicles().size(),
                    result.placedCount(), result.unplaced().size(), result.meta().elapsedMillis(),
                    result.meta().budgetExhausted() ? " (budget exhausted)" : "");
            return preview(row, header, copy, in.held(), meta(result.meta()));
        });
    }

    /** The first step of a whole-plan preview: the checks of {@link #calculationInputs}, the inputs applied when given. */
    private PreviewBasis planPreviewBasis(UUID loadPlanId, Long expectedVersion, Inputs inputs, CurrentUser actor) {
        LoadPlanJpaEntity header = read(loadPlanId);
        requireVersion(header, expectedVersion);
        LoadPlan plan = store.load(header);
        requireCalculable(plan);
        if (inputs != null) {
            // The order of setInputs: the orders' tasks first. The plan's own row is never locked here.
            lockPicksOf(inputs.shipmentIds());
            applyInputs(plan, inputs.shipmentIds(), inputs.vehicleTypeIds(), inputs.selectionMode(),
                    inputs.fillOrderLineIds(), actor.userId(), clock.instant());
        }
        return new PreviewBasis(calculationOf(plan), plan.snapshot());
    }

    /** XEP-THU: as {@link #recalculateVehicle}, shown and not stored; the plan and layouts are the whole plan's. */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Preview previewVehicle(UUID loadPlanId, int seq, Long expectedVersion, List<UUID> addPackageIds,
                                  CurrentUser actor) {
        PreviewBasis basis = reads.execute(status -> {
            LoadPlanJpaEntity header = read(loadPlanId);
            requireVersion(header, expectedVersion);
            LoadPlan plan = store.load(header);
            return new PreviewBasis(vehicleOf(plan, seq, addPackageIds), plan.snapshot());
        });
        Calculation in = basis.calculation();
        LoadPlanResult result = solver.apply(in.request());
        return writes.execute(status -> {
            LoadPlanJpaEntity header = read(loadPlanId);
            requireVersion(header, expectedVersion);
            Instant now = clock.instant();
            LoadPlan copy = LoadPlan.restore(basis.snapshot());
            copy.applyVehicleRecalculation(seq, result, in.cartons(), now);
            List<UUID> given = in.request().cartons().stream().map(c -> UUID.fromString(c.ref())).toList();
            List<UUID> added = addPackageIds == null ? List.of() : List.copyOf(new LinkedHashSet<>(addPackageIds));
            LoadPlanPreviewJpaEntity row = previewStore.replace(Identifiers.newId(), loadPlanId,
                    LoadPlanPreviewKind.VEHICLE, seq, header.getVersion(), null,
                    new LoadPlanPreviewStore.StoredPreview(result, null, given, added), actor.userId(), now);
            log.info("Load plan {} preview {} (VEHICLE {}) calculated on version {}: {} placed, {} unplaced", copy.code(),
                    row.getId(), seq, header.getVersion(), result.placedCount(), result.unplaced().size());
            return preview(row, header, copy, in.held(), header.getSolverMeta());
        });
    }

    /**
     * The preview as the caller sees it: {@code copy} is the plan as it would be saved, shown at the version it was
     * calculated on, with every vehicle drawn from the parcels as the search saw them. The header is only read.
     */
    private Preview preview(LoadPlanPreviewJpaEntity row, LoadPlanJpaEntity header, LoadPlan copy,
                            Map<UUID, LoadPlanParcels.Parcel> held, Map<String, Object> solverMeta) {
        PlanDetail shown = detail(header, copy, held, solverMeta);
        List<Layout> layouts = copy.activeVehicles().stream().map(v -> layoutOf(v, held)).toList();
        return new Preview(row.getId(), row.getKind().name(), row.getVehicleSeq(), row.getBaseVersion(),
                row.getExpiresAt(), shown, layouts);
    }

    /**
     * XEP-THU: applies the stored answer through the methods the direct path uses, in one write transaction, in this
     * order: the preview (404 if it is not the caller's, this plan's or live); for a preview with inputs the orders'
     * tasks, as {@link #setInputs} locks them, before the plan's row; the plan's row and the version the dispatcher
     * saw (409 {@code OPTIMISTIC_LOCK}), which must also be the version the preview was calculated on (409
     * {@code LOAD_PLAN_PREVIEW_STALE}); the inputs applied for real, claiming the parcels (a race ends in
     * {@link #claim}'s 409); the stored answer checked against the plan as it is now ({@link #requireStillFits}); the
     * answer applied; the preview deleted; the plan saved. Every change to a plan moves its version, so a plan at the
     * version of the preview is the plan that was calculated: the checks after it are a second line, not the first.
     */
    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "load-plan", resourceId = "#loadPlanId",
            details = "{previewId: #previewId, kind: #result?.kind(), vehicleSeq: #result?.vehicleSeq(), "
                    + "vehicles: #result?.plan()?.vehicles()?.size(), unplaced: #result?.plan()?.unplacedCount()}")
    public AcceptedPreview acceptPreview(UUID loadPlanId, UUID previewId, Long expectedVersion, CurrentUser actor) {
        Instant now = clock.instant();
        LoadPlanPreviewJpaEntity row = previewStore.find(previewId)
                .filter(p -> p.getLoadPlanId().equals(loadPlanId) && p.getCreatedBy().equals(actor.userId())
                        && p.getExpiresAt().isAfter(now))
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND));
        LoadPlanPreviewStore.StoredInputs inputs = previewStore.inputsOf(row);
        if (inputs != null) {
            lockPicksOf(inputs.shipmentIds());
        }
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        if (row.getBaseVersion() != header.getVersion()) {
            throw stalePreview("it was calculated on version %d and the plan is at %d".formatted(row.getBaseVersion(),
                    header.getVersion()));
        }
        LoadPlan plan = store.load(header);
        if (inputs != null) {
            applyInputs(plan, inputs.shipmentIds(), inputs.vehicleTypeIds(), inputs.selectionMode(),
                    inputs.fillOrderLineIds(), actor.userId(), now);
        }
        Map<UUID, LoadPlanParcels.Parcel> held = parcels.of(plan.activePackageIds());
        LoadPlanParcels.requireMeasured(held.values());
        Map<UUID, CargoPackage> cartons = cartons(held);
        LoadPlanPreviewStore.StoredPreview stored = previewStore.resultOf(row);
        LoadPlanResult result = stored.result();
        requireStillFits(row, stored, plan, cartons);
        if (row.getKind() == LoadPlanPreviewKind.VEHICLE) {
            plan.applyVehicleRecalculation(row.getVehicleSeq(), result, cartons, now);
        } else {
            plan.applyCalculation(result, stored.specs(), Identifiers::newId, actor.userId(), now, cartons);
            header.setSolverMeta(meta(result.meta()));
        }
        previewStore.remove(row);
        PlanDetail saved = saved(plan, header, now);
        log.info("Load plan {} preview {} ({}) accepted: {} vehicle(s), {} placed, {} unplaced", plan.code(), previewId,
                row.getKind(), saved.vehicles().size(), saved.placedCount(), saved.unplacedCount());
        return new AcceptedPreview(saved, row.getKind().name(), row.getVehicleSeq());
    }

    /**
     * The stored answer still describes this plan: it names every parcel the plan holds exactly once and no other;
     * the vehicle types it was solved for are still usable; and every vehicle it lays out passes the loading rules with
     * the cartons as they are now (BR-10) - a carton offered to the plan after the preview whose spec was corrected
     * meanwhile no longer fits where it was drawn. A vehicle preview must find its vehicle still carrying the parcels
     * the solver was given, less those taken from the tray, which must still be there. Anything else is 409
     * {@code LOAD_PLAN_PREVIEW_STALE}.
     */
    private void requireStillFits(LoadPlanPreviewJpaEntity row, LoadPlanPreviewStore.StoredPreview stored,
                                  LoadPlan plan, Map<UUID, CargoPackage> cartons) {
        LoadPlanResult result = stored.result();
        Set<UUID> answered = new LinkedHashSet<>();
        int answers = 0;
        for (PlannedVehicle pv : result.vehicles()) {
            for (Placement p : pv.placements()) {
                answered.add(UUID.fromString(p.ref()));
                answers++;
            }
        }
        for (var u : result.unplaced()) {
            answered.add(UUID.fromString(u.ref()));
            answers++;
        }
        if (answers != answered.size()) {
            throw stalePreview("a parcel is named twice");
        }
        if (row.getKind() == LoadPlanPreviewKind.VEHICLE) {
            LoadPlan.Vehicle vehicle = plan.activeVehicles().stream().filter(v -> v.seq() == row.getVehicleSeq())
                    .findFirst().orElseThrow(() -> stalePreview("vehicle %d is no longer in the plan"
                            .formatted(row.getVehicleSeq())));
            Set<UUID> added = new LinkedHashSet<>(stored.addPackageIds() == null ? List.of() : stored.addPackageIds());
            Set<UUID> expected = new LinkedHashSet<>();
            vehicle.placements().forEach(p -> expected.add(p.packageId()));
            expected.addAll(added);
            if (!expected.equals(new HashSet<>(stored.given() == null ? List.of() : stored.given()))
                    || !plan.unplacedPackageIds().containsAll(added) || !expected.equals(answered)
                    || result.vehicles().size() > 1) {
                throw stalePreview("vehicle %d no longer holds what it was solved with".formatted(vehicle.seq()));
            }
            requireFits(vehicle.spec(), result.vehicles().stream().flatMap(v -> v.placements().stream()).toList(),
                    cartons);
            return;
        }
        if (!answered.equals(plan.activePackageIds())) {
            throw stalePreview("the plan's parcels are not the ones it was calculated for");
        }
        requireUsableTypes(stored.specs().keySet());
        for (PlannedVehicle pv : result.vehicles()) {
            VehicleSpec spec = stored.specs().get(pv.vehicleTypeId());
            if (spec == null) {
                throw stalePreview("vehicle type %s is not among those it was calculated for".formatted(pv.vehicleCode()));
            }
            requireFits(spec, pv.placements(), cartons);
        }
    }

    private static void requireFits(VehicleSpec spec, List<Placement> placements, Map<UUID, CargoPackage> cartons) {
        List<PlacementValidator.Item> items = new ArrayList<>();
        for (Placement p : placements) {
            CargoPackage c = cartons.get(UUID.fromString(p.ref()));
            if (c == null) {
                throw stalePreview("parcel %s has no sizes now".formatted(p.ref()));
            }
            items.add(new PlacementValidator.Item(c, p.x(), p.y(), p.z(), p.w(), p.h(), p.d()));
        }
        if (!PlacementValidator.validate(spec, items).isEmpty()) {
            throw stalePreview("a vehicle %s layout breaks a loading rule with the parcels as they are now"
                    .formatted(spec.code()));
        }
    }

    private static BusinessException stalePreview(String why) {
        return new BusinessException(ErrorCode.LOAD_PLAN_PREVIEW_STALE, "The preview no longer describes the plan: " + why);
    }

    /**
     * XEP-THU: the caller's own preview of this plan is dropped; nobody else's is touched and an id that is gone is
     * answered as if it had just been dropped, so a page that leaves twice does no harm. The plan itself must exist and
     * be in the caller's warehouses.
     */
    @Override
    public void discardPreview(UUID loadPlanId, UUID previewId, CurrentUser actor) {
        read(loadPlanId);
        previewStore.discard(previewId, loadPlanId, actor.userId());
    }

    // ------------------------------------------------------------------ layouts (FE #71)

    @Override
    @Transactional(readOnly = true)
    public Layout layout(UUID loadPlanId, int seq) {
        LoadPlanJpaEntity header = read(loadPlanId);
        LoadPlan plan = store.load(header);
        LoadPlan.Vehicle vehicle = plan.requireVehicle(seq);
        return layoutOf(vehicle, parcels.of(placedOn(List.of(vehicle))));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Layout> layouts(UUID loadPlanId) {
        LoadPlanJpaEntity header = read(loadPlanId);
        LoadPlan plan = store.load(header);
        List<LoadPlan.Vehicle> vehicles = plan.activeVehicles();
        Map<UUID, LoadPlanParcels.Parcel> described = parcels.of(placedOn(vehicles));
        return vehicles.stream().map(v -> layoutOf(v, described)).toList();
    }

    /**
     * A stored vehicle as the viewer's {@link Layout}, through {@link Layouts#of} - the one mapper of the estimate and
     * the plan: the stored places are handed to it as the planner's answer for that vehicle, with their load order
     * ({@link LoadPlanner#loadSequence}, which also orders a hand-edited vehicle). {@code label} is the parcel's label
     * code, {@code partName} its SKU ({@code SKU n/N} for a kit part).
     */
    private static Layout layoutOf(LoadPlan.Vehicle vehicle, Map<UUID, LoadPlanParcels.Parcel> described) {
        List<CargoPackage> cartons = new ArrayList<>();
        List<PlacementValidator.Item> items = new ArrayList<>();
        for (LoadPlan.Placed p : vehicle.placements()) {
            CargoPackage c = described.get(p.packageId()).carton();
            cartons.add(c);
            items.add(new PlacementValidator.Item(c, p.x(), p.y(), p.z(), p.w(), p.h(), p.d()));
        }
        int[] sequence = LoadPlanner.loadSequence(items);
        List<Placement> placements = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            LoadPlan.Placed p = vehicle.placements().get(i);
            CargoPackage c = cartons.get(i);
            placements.add(new Placement(c.ref(), null, c.partCode(), c.kitGroup(), p.x(), p.y(), p.z(), p.w(), p.h(),
                    p.d(), c.lengthMm(), c.widthMm(), c.heightMm(), p.orientation(), c.rotatable(), c.weightKg(),
                    sequence[i], false));
        }
        placements.sort(Comparator.comparingInt(Placement::loadSequence));
        VehicleSpec spec = vehicle.spec();
        PlannedVehicle planned = new PlannedVehicle(spec.typeId(), spec.code(), vehicle.seq(), placements,
                vehicle.usedVolumeMm3(), vehicle.usedWeightKg(), vehicle.volumeFillPct(), vehicle.weightFillPct());
        LoadPlanRequest request = new LoadPlanRequest(cartons, List.of(spec), SelectionMode.SINGLE_TYPE, List.of(),
                KitDistribution.AUTO, false, null, 0L, null);
        Map<String, String> labels = new HashMap<>();
        described.forEach((id, p) -> labels.put(id.toString(), p.row().getLabelCode()));
        return Layouts.of(request, new LoadPlanResult(List.of(planned), List.of(), null),
                c -> labels.get(c.ref())).vehicles().getFirst();
    }

    private static List<UUID> placedOn(List<LoadPlan.Vehicle> vehicles) {
        List<UUID> ids = new ArrayList<>();
        vehicles.forEach(v -> v.placements().forEach(p -> ids.add(p.packageId())));
        return ids;
    }

    // ------------------------------------------------------------------ manual edit (BR-11)

    @Override
    public PlanDetail editPlacements(UUID loadPlanId, PlacementEdit edit, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, edit.expectedVersion());
        LoadPlan plan = store.load(header);
        List<LoadPlan.VehicleEdit> edits = new ArrayList<>();
        List<FieldError> problems = new ArrayList<>();
        for (VehicleBoxes v : edit.vehicles() == null ? List.<VehicleBoxes>of() : edit.vehicles()) {
            List<LoadPlan.Placed> boxes = new ArrayList<>();
            for (BoxPosition b : v.boxes() == null ? List.<BoxPosition>of() : v.boxes()) {
                Orientation o = null;
                if (b.orientation() != null && !b.orientation().isBlank()) {
                    try {
                        o = Orientation.ofCode(b.orientation().trim().toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException e) {
                        problems.add(new FieldError(String.valueOf(b.ref()), "LWH, LHW, WLH, WHL, HLW or HWL",
                                "LOAD_PLAN_ORIENTATION_INVALID"));
                    }
                }
                boxes.add(new LoadPlan.Placed(b.ref(), b.xMm(), b.yMm(), b.zMm(), b.wMm(), b.hMm(), b.dMm(), o));
            }
            edits.add(new LoadPlan.VehicleEdit(v.seq(), boxes));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid orientation", problems);
        }
        Map<UUID, CargoPackage> cartons = cartons(parcels.of(plan.activePackageIds()));
        Instant now = clock.instant();
        plan.editPlacements(edits, edit.tray() == null ? List.of() : edit.tray(), cartons, now);
        log.info("Load plan {} edited by hand: {} placed, {} on the tray", plan.code(), plan.placedPackageIds().size(),
                plan.unplacedPackageIds().size());
        return saved(plan, header, now);
    }

    // ------------------------------------------------------------------ BR-13, confirmation, reopening, cancellation

    @Override
    public PlanDetail acknowledgeUnplaced(UUID loadPlanId, Long expectedVersion, String note, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        Map<UUID, LoadPlanParcels.Parcel> held = parcels.of(plan.activePackageIds());
        if (plan.status() == LoadPlanStatus.PLANNED) {
            requirePartialAllowed(plan, held);
        }
        Instant now = clock.instant();
        plan.acknowledgeUnplaced(actor.userId(), now, note, cartons(held));
        return saved(plan, header, now);
    }

    @Override
    public PlanDetail confirm(UUID loadPlanId, Long expectedVersion, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        Map<UUID, LoadPlanParcels.Parcel> held = parcels.of(plan.activePackageIds());
        Map<UUID, ShipmentJpaEntity> leavingRows = new HashMap<>();
        if (plan.status() == LoadPlanStatus.PLANNED) {
            if (plan.placedPackageIds().isEmpty()) {
                throw new BusinessException(ErrorCode.LOAD_PLAN_EMPTY,
                        "Load plan %s has no package placed: nothing to confirm".formatted(plan.code()));
            }
            requirePartialAllowed(plan, held);
            // Round 3 m-2 / R3-4: returned goods riding with the next batch are placed on a vehicle carrying it - caught
            // here, before anything is loaded, not at the dock.
            if (ridingTogether != null) {
                Map<UUID, Set<UUID>> vehiclesOfShipment = new HashMap<>();
                plan.activeVehicles().forEach(v -> v.placements().forEach(placement -> {
                    LoadPlanParcels.Parcel parcel = held.get(placement.packageId());
                    UUID shipmentId = parcel == null ? null : parcel.row().getShipmentId();
                    if (shipmentId != null) {
                        vehiclesOfShipment.computeIfAbsent(shipmentId, k -> new HashSet<>()).add(v.id());
                    }
                }));
                ridingTogether.requireRidersWithTheirBatch(vehiclesOfShipment);
            }
            // 09 BR-01: what leaves still waits for dispatch (locked: nothing hands it over or cancels it meanwhile).
            Set<UUID> leaving = new HashSet<>();
            plan.placedPackageIds().forEach(id -> {
                UUID shipmentId = held.get(id).row().getShipmentId();
                if (shipmentId != null) {
                    leaving.add(shipmentId);
                }
            });
            for (ShipmentJpaEntity s : shipmentLocks.lock(leaving)) {
                if (s.getStatus() != ShipmentStatus.READY_TO_DISPATCH) {
                    throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT, ("Shipment %s is %s; take it out "
                            + "of the plan").formatted(s.getCode(), s.getStatus()));
                }
                leavingRows.put(s.getId(), s);
            }
        }
        Instant now = clock.instant();
        List<LoadPlan.Vehicle> vehicles = plan.confirm(actor.userId(), now, cartons(held));
        // BR-56 (XR-7, 11/12/2026): one shipment per vehicle - a shipment placed on several vehicles is split now, under
        // the shipments' locks just taken; the plan's members name the new shipments before the plan is stored, and the
        // parcels follow them after (the order tg_package_in_load_plan accepts).
        ShipmentsPerVehicle.Split split = perVehicle().split(plan, leavingRows, actor.userId(), now);
        LoadPlanJpaEntity after = store.save(plan, header, now);
        perVehicle().moveParcels(split);
        openVehicleLoads(plan, vehicles, held, actor.userId(), now);
        log.info("Load plan {} confirmed: {} vehicle(s), {} package(s) left behind", plan.code(), vehicles.size(),
                plan.members().stream().filter(m -> m.releaseReason() == LoadPlanReleaseReason.LEFT_BEHIND
                        && now.equals(m.releasedAt())).count());
        return detail(after, plan);
    }

    /**
     * 09 §4.2 step 4-5 (SCRUM-392): one PLANNED dispatch load per vehicle, its manifest the shipments whose parcels the
     * plan placed on it. Since BR-56 (11/12/2026) each of them is on this vehicle only - the confirmation split the
     * others ({@link ShipmentsPerVehicle}) - so each trip lists its own shipments; a shipment on a live trip elsewhere is
     * refused ({@code SHIPMENT_ON_ANOTHER_LOAD}, and tg_dispatch_load_shipment_check in the database).
     */
    private void openVehicleLoads(LoadPlan plan, List<LoadPlan.Vehicle> vehicles, Map<UUID, LoadPlanParcels.Parcel> held,
                                  UUID by, Instant at) {
        Map<UUID, UUID> shipmentOf = new HashMap<>();
        plan.members().forEach(m -> shipmentOf.put(m.packageId(), m.shipmentId()));
        Set<UUID> allShipments = new HashSet<>();
        vehicles.forEach(v -> v.placements().forEach(p -> allShipments.add(shipmentOf.get(p.packageId()))));
        Map<UUID, ShipmentJpaEntity> rows = shipments.findAllById(allShipments).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        // Open manifests elsewhere (none for a shipment waiting for this plan; another plan's vehicle would be one).
        Map<UUID, UUID> elsewhere = new HashMap<>();
        loadMembers.findByShipmentIdInAndActiveTrue(allShipments).forEach(m -> elsewhere.put(m.getShipmentId(),
                m.getLoadId()));
        Map<UUID, String> elsewhereCodes = elsewhere.isEmpty() ? Map.of() : loads.findByIdIn(Set.copyOf(
                elsewhere.values())).stream().collect(Collectors.toMap(DispatchLoadJpaEntity::getId,
                DispatchLoadJpaEntity::getCode));
        // 09 BR-24 (XR-2): each trip is given its trip code now, from the warehouse's counter of the day.
        String prefix = warehouses.findWarehouse(plan.warehouseId()).map(w -> w.prefix())
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        for (LoadPlan.Vehicle v : vehicles) {
            DispatchLoad load = DispatchLoad.planFullTruckload(Identifiers.newId(),
                    tripCodes.issue(plan.warehouseId(), prefix, at), Identifiers.newId(), plan.warehouseId(), v.id());
            Set<UUID> onVehicle = new java.util.LinkedHashSet<>();
            v.placements().forEach(p -> onVehicle.add(shipmentOf.get(p.packageId())));
            for (UUID shipmentId : onVehicle) {
                ShipmentJpaEntity row = rows.get(shipmentId);
                String other = elsewhere.containsKey(shipmentId) ? elsewhereCodes.getOrDefault(elsewhere.get(shipmentId),
                        "?") : null;
                load.addShipment(new DispatchLoad.ShipmentFacts(row.getId(), row.getCode(), row.getWarehouseId(),
                        row.getStatus(), other), by, at);
            }
            loadStore.insert(load);
        }
    }

    @Override
    public PlanDetail reopen(UUID loadPlanId, Long expectedVersion, String reason, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        List<DispatchLoadJpaEntity> vehicleLoads = loadsOf(plan);
        Instant now = clock.instant();
        plan.reopen(reason, loadingStarted(vehicleLoads), controlledCancelled(vehicleLoads), actor.userId(), now);
        PlanDetail detail = saved(plan, header, now);
        cancelLoads(vehicleLoads, "Load plan %s reopened: %s".formatted(plan.code(), reason.trim()),
                actor.userId(), now);
        return reread(plan.id(), detail);
    }

    @Override
    public PlanDetail cancel(UUID loadPlanId, Long expectedVersion, String reason, CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        List<DispatchLoadJpaEntity> vehicleLoads = loadsOf(plan);
        Instant now = clock.instant();
        if (!plan.cancel(reason, loadingStarted(vehicleLoads), controlledCancelled(vehicleLoads), actor.userId(),
                now)) {
            return detail(header, plan);
        }
        PlanDetail detail = saved(plan, header, now);
        cancelLoads(vehicleLoads, "Load plan %s cancelled: %s".formatted(plan.code(), reason.trim()),
                actor.userId(), now);
        log.info("Load plan {} cancelled: {}", plan.code(), reason.trim());
        return reread(plan.id(), detail);
    }

    @Override
    public PlanDetail cancelControlled(UUID loadPlanId, Long expectedVersion, UnloadReasonCode code, String note,
                                       CurrentUser actor) {
        LoadPlanJpaEntity header = lock(loadPlanId, expectedVersion);
        LoadPlan plan = store.load(header);
        List<DispatchLoadJpaEntity> vehicleLoads = loadsOf(plan);
        Instant now = clock.instant();
        boolean vehicleLeft = vehicleLoads.stream().anyMatch(l -> l.getStatus().hasLeft());
        if (!plan.cancelControlled(code, note, vehicleLeft, actor.userId(), now)) {
            return detail(header, plan);
        }
        PlanDetail detail = saved(plan, header, now);
        // Lock order: the plan's row (taken), then its loads' rows in id order. Vehicles being loaded keep their
        // scanned parcels locked (pending unloads); the others are called off the plain way (LP-11).
        String why = "Load plan %s cancelled under control (%s): %s".formatted(plan.code(), code, note.trim());
        vehicleLoads.stream().filter(l -> l.getStatus().isOpen()).map(DispatchLoadJpaEntity::getId).sorted()
                .forEach(id -> loads.lockById(id).ifPresent(row -> {
                    DispatchLoad load = loadStore.load(row);
                    boolean called = load.status() == LoadStatus.LOADING
                            ? load.cancelControlled(code, note, actor.userId(), now)
                            : CANCELLABLE.contains(load.status()) && load.cancel(why, actor.userId(), now);
                    if (called) {
                        loadStore.save(load, row);
                        log.info("Load {} cancelled with its plan under control: {} parcel(s) to scan off", load.code(),
                                load.pendingUnloads().size());
                    }
                }));
        log.info("Load plan {} cancelled under control ({}: {})", plan.code(), code, LogSafe.text(note.trim()));
        return reread(plan.id(), detail);
    }

    /** The detail again after the loads changed (their status shows on the vehicles). */
    private PlanDetail reread(UUID planId, PlanDetail fallback) {
        return plans.findById(planId).map(h -> detail(h, store.load(h))).orElse(fallback);
    }

    // ------------------------------------------------------------------ reconciliation (piece check)

    @Override
    @Transactional(readOnly = true)
    public Reconciliation reconciliation(UUID loadPlanId) {
        LoadPlanJpaEntity header = read(loadPlanId);
        LoadPlan plan = store.load(header);
        Set<UUID> placed = plan.placedPackageIds();
        Map<UUID, Boolean> counted = new LinkedHashMap<>();  // package id -> left behind
        for (LoadPlan.Member m : plan.members()) {
            if (m.active() || plan.status() == LoadPlanStatus.CANCELLED
                    && m.releaseReason() == LoadPlanReleaseReason.PLAN_CANCELLED) {
                counted.put(m.packageId(), false);
            } else if (m.releaseReason() == LoadPlanReleaseReason.LEFT_BEHIND
                    || m.releaseReason() == LoadPlanReleaseReason.VEHICLE_DROPPED
                    || m.releaseReason() == LoadPlanReleaseReason.REMOVED_FROM_VEHICLE) {
                // Left in the warehouse: at the confirmation, with a vehicle dropped from the plan (SCRUM-474), or taken
                // off a vehicle under its controlled cancel (09 §4.2 step 9).
                counted.put(m.packageId(), true);
            }
        }
        Map<UUID, UUID> shipmentOf = new HashMap<>();
        plan.members().forEach(m -> shipmentOf.put(m.packageId(), m.shipmentId()));
        Set<UUID> shipmentIds = counted.keySet().stream().map(shipmentOf::get).collect(Collectors.toSet());
        Map<UUID, ShipmentJpaEntity> shipmentRows = shipments.findAllById(shipmentIds).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, OrderSummary> orders = parcels.ordersOf(shipmentRows.values());
        // A shipment's parcels: those it holds now, and those the plan counted under it (a left-behind parcel moved
        // to the shipment split off at the confirmation, SCRUM-392, still counts where it was planned).
        Map<UUID, Set<UUID>> sealedByShipment = new HashMap<>();
        packages.findByShipmentIdIn(shipmentIds).stream().filter(p -> !p.getStatus().gone())
                .forEach(p -> sealedByShipment.computeIfAbsent(p.getShipmentId(), k -> new HashSet<>()).add(p.getId()));
        counted.keySet().forEach(id -> sealedByShipment.computeIfAbsent(shipmentOf.get(id), k -> new HashSet<>())
                .add(id));

        Map<UUID, int[]> byShipment = new TreeMap<>();
        int[] total = new int[4];
        counted.forEach((packageId, leftBehind) -> {
            int[] t = byShipment.computeIfAbsent(shipmentOf.get(packageId), k -> new int[4]);
            boolean isPlaced = !leftBehind && placed.contains(packageId);
            for (int[] c : new int[][] {t, total}) {
                c[0]++;
                if (isPlaced) {
                    c[1]++;
                } else {
                    c[2]++;
                }
                if (leftBehind) {
                    c[3]++;
                }
            }
        });
        List<PieceCount> perShipment = new ArrayList<>();
        Map<UUID, int[]> byOrder = new LinkedHashMap<>();
        byShipment.forEach((shipmentId, c) -> {
            ShipmentJpaEntity s = shipmentRows.get(shipmentId);
            int all = sealedByShipment.getOrDefault(shipmentId, Set.of()).size();
            perShipment.add(count(shipmentId.toString(), s == null ? null : s.getCode(), c, all - c[0]));
            if (s != null) {
                int[] o = byOrder.computeIfAbsent(s.getOrderId(), k -> new int[5]);
                for (int i = 0; i < 4; i++) {
                    o[i] += c[i];
                }
                o[4] += all - c[0];
            }
        });
        List<PieceCount> perOrder = new ArrayList<>();
        byOrder.forEach((orderId, c) -> {
            OrderSummary order = orders.get(orderId);
            perOrder.add(count(orderId.toString(), order == null ? null : order.orderNumber(), c, c[4]));
        });
        int notInPlan = perShipment.stream().mapToInt(PieceCount::notInPlan).sum();
        return new Reconciliation(count(plan.id().toString(), plan.code(), total, notInPlan), perShipment, perOrder,
                estimates.compare(orders.values(), parcels.of(counted.keySet()).values(), plan.activeVehicles()));
    }

    private static PieceCount count(String key, String code, int[] c, int notInPlan) {
        return new PieceCount(key, code, c[0], c[1], c[2], c[3], notInPlan, c[0] == c[1] + c[2]);
    }

    // ------------------------------------------------------------------ LoadPlanReleases

    @Override
    public void requireNotPlanned(Collection<UUID> packageIds) {
        if (packageIds.isEmpty()) {
            return;
        }
        List<LoadPlanPackageJpaEntity> held = members.findByPackageIdInAndActiveTrue(packageIds);
        if (!held.isEmpty()) {
            String codes = held.stream().map(LoadPlanPackageJpaEntity::getLoadPlanId).distinct()
                    .map(id -> plans.findById(id).map(LoadPlanJpaEntity::getCode).orElse("?")).sorted()
                    .collect(Collectors.joining(", "));
            throw new BusinessException(ErrorCode.PACKAGE_IN_LOAD_PLAN,
                    "The package is in load plan %s; take its shipment out of the plan first".formatted(codes));
        }
    }

    @Override
    public void releaseShipment(UUID shipmentId, Instant at) {
        List<UUID> planIds = members.findByShipmentIdAndActiveTrue(shipmentId).stream()
                .map(LoadPlanPackageJpaEntity::getLoadPlanId).distinct().sorted().toList();
        for (UUID planId : planIds) {
            LoadPlanJpaEntity header = plans.lockById(planId).orElseThrow();
            LoadPlan plan = store.load(header);
            List<DispatchLoadJpaEntity> vehicleLoads = loadsOf(plan);
            // SCRUM-474 UNLOAD-REOPEN: a plan that had a vehicle called off under control counts as loading started for good.
            boolean reopened = plan.dropShipment(shipmentId,
                    loadingStarted(vehicleLoads) || controlledCancelled(vehicleLoads), at);
            plan.refreshUsage(cartons(parcels.of(plan.placedPackageIds())));
            store.save(plan, header, at);
            if (reopened) {
                cancelLoads(vehicleLoads, "Load plan %s back to PLANNED: an order in it was cancelled"
                        .formatted(plan.code()), null, at);
            }
            log.info("Shipment {} of a cancelled order left load plan {}{}", shipmentId, plan.code(),
                    reopened ? " (back to PLANNED)" : "");
        }
    }

    // ------------------------------------------------------------------ internals

    private LoadPlanJpaEntity read(UUID loadPlanId) {
        LoadPlanJpaEntity header = plans.findById(loadPlanId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_PLAN_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        return header;
    }

    /** The plan's row lock, its warehouse in scope, and the version the change was decided on. */
    private LoadPlanJpaEntity lock(UUID loadPlanId, Long expectedVersion) {
        LoadPlanJpaEntity header = plans.lockById(loadPlanId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_PLAN_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        requireVersion(header, expectedVersion);
        return header;
    }

    /** The version the change was decided on is still the plan's. */
    private static void requireVersion(LoadPlanJpaEntity header, Long expectedVersion) {
        if (expectedVersion == null || expectedVersion != header.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load plan %s changed since version %s (now %d): "
                    + "reload it").formatted(header.getCode(), expectedVersion, header.getVersion()));
        }
    }

    private PlanDetail saved(LoadPlan plan, LoadPlanJpaEntity header, Instant at) {
        LoadPlanJpaEntity after = claim(() -> store.save(plan, header, at));
        return detail(after, plan);
    }

    /** BR-09 under concurrency: the partial unique index is the referee; the loser gets the same 409 as the check. */
    private static LoadPlanJpaEntity claim(java.util.function.Supplier<LoadPlanJpaEntity> write) {
        try {
            return write.get();
        } catch (DataIntegrityViolationException raced) {
            String message = String.valueOf(raced.getMostSpecificCause().getMessage());
            if (message.contains("uk_load_plan_package_active")) {
                throw new BusinessException(ErrorCode.LOAD_PLAN_PACKAGE_TAKEN,
                        "A package of these shipments was just taken by another load plan (09 BR-09)");
            }
            if (message.contains("tg_load_plan_package_check")) {
                throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                        "A shipment of the plan no longer waits for dispatch as a full truckload");
            }
            if (message.contains("tg_package_awaiting_unload")) {
                throw new BusinessException(ErrorCode.PACKAGE_UNLOAD_PENDING,
                        "A package of these shipments is still to be scanned off a vehicle that was called off");
            }
            throw raced;
        }
    }

    /**
     * LP-4 / PACK-PARTIAL: an order that does not allow partial shipments leaves whole with this plan - nothing of it
     * left behind on the tray, and every unit it must ship together placed in this plan: one not packed yet, or packed
     * in a shipment in no plan or in another plan, makes it a partial shipment. "Together" is the order's count
     * ({@code OrderService.unitsDueTogether}): for an order with a delivery schedule, the batch released, not the whole
     * order - its later batches are planned shipments of their own, not goods left behind (4B-8, 17 BR-15). An order
     * the order module no longer answers for is held to its whole remainder ({@link PartialShipments}). Orders whose
     * parcels carry no contents (packed before contents were recorded) are not counted.
     */
    private void requirePartialAllowed(LoadPlan plan, Map<UUID, LoadPlanParcels.Parcel> held) {
        Map<UUID, OrderSummary> refused = new TreeMap<>();
        for (UUID id : plan.unplacedPackageIds()) {
            OrderSummary order = held.get(id).order();
            if (order != null && !allowsPartial(order)) {
                refused.put(order.orderId(), order);
            }
        }
        Set<UUID> placed = plan.placedPackageIds();
        Map<UUID, Integer> leaving = new HashMap<>();
        Map<UUID, OrderSummary> ordersInPlan = new HashMap<>();
        held.values().forEach(p -> {
            if (p.order() != null) {
                ordersInPlan.put(p.order().orderId(), p.order());
            }
        });
        Map<UUID, UUID> orderOfPackage = new HashMap<>();
        held.values().forEach(p -> orderOfPackage.put(p.packageId(), p.order() == null ? null : p.order().orderId()));
        Set<UUID> recorded = new HashSet<>();
        for (var line : packageLines.of(held.keySet())) {
            UUID orderId = orderOfPackage.get(line.packageId());
            if (orderId != null) {
                recorded.add(orderId);
                if (placed.contains(line.packageId())) {
                    leaving.merge(orderId, line.quantity(), Integer::sum);
                }
            }
        }
        Set<UUID> whole = new HashSet<>();
        ordersInPlan.forEach((orderId, order) -> {
            if (!allowsPartial(order) && recorded.contains(orderId)) {
                whole.add(orderId);
            }
        });
        Map<UUID, Integer> together = parcels.unitsDueTogether(whole);
        for (UUID orderId : whole) {
            OrderSummary order = ordersInPlan.get(orderId);
            int due = together.getOrDefault(orderId, PartialShipments.outstandingUnits(order));
            if (leaving.getOrDefault(orderId, 0) < due) {
                refused.put(orderId, order);
            }
        }
        if (!refused.isEmpty()) {
            List<String> numbers = refused.values().stream().map(OrderSummary::orderNumber).sorted().toList();
            throw new BusinessException(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, ("Order(s) %s do not allow "
                    + "partial shipments, and this plan does not take all they must ship together: place every package "
                    + "of the order (of its delivery batch released) in this plan, or ask Sales to allow partial shipment "
                    + "(LP-4)").formatted(String.join(", ", numbers)),
                    numbers.stream().map(n -> FieldError.of("orderNumber", n)).toList());
        }
    }

    private static boolean allowsPartial(OrderSummary order) {
        return PartialShipments.mayShipInParts(order);
    }

    private List<DispatchLoadJpaEntity> loadsOf(LoadPlan plan) {
        List<UUID> vehicleIds = plan.vehicles().stream().map(LoadPlan.Vehicle::id).toList();
        return vehicleIds.isEmpty() ? List.of() : loads.findByLoadPlanVehicleIdIn(vehicleIds);
    }

    /** BR-14: a vehicle of the plan is being loaded, or left. */
    private static boolean loadingStarted(List<DispatchLoadJpaEntity> vehicleLoads) {
        return vehicleLoads.stream().anyMatch(l -> LOADING.contains(l.getStatus()));
    }

    /**
     * SCRUM-474 UNLOAD-REOPEN: a vehicle of the plan was once called off under control (its load carries the reason
     * code): the plan counts as "loading started" for good, though no vehicle is loading now.
     */
    private static boolean controlledCancelled(List<DispatchLoadJpaEntity> vehicleLoads) {
        return vehicleLoads.stream().anyMatch(l -> l.getCancelReasonCode() != null);
    }

    /**
     * LP-11: the vehicles' loads not loading yet - assigned ones included, their vehicle and driver free again (BR-49) -
     * are cancelled with the reason.
     */
    private void cancelLoads(List<DispatchLoadJpaEntity> vehicleLoads, String reason, UUID by, Instant at) {
        vehicleLoads.stream().filter(l -> CANCELLABLE.contains(l.getStatus())).map(DispatchLoadJpaEntity::getId)
                .sorted().forEach(id -> loads.lockById(id).ifPresent(header -> {
                    DispatchLoad load = loadStore.load(header);
                    if (CANCELLABLE.contains(load.status()) && load.cancel(reason, by, at)) {
                        loadStore.save(load, header);
                        log.info("Load {} cancelled: {}", load.code(), reason);
                    }
                }));
    }

    private static Map<UUID, CargoPackage> cartons(Map<UUID, LoadPlanParcels.Parcel> described) {
        Map<UUID, CargoPackage> out = new LinkedHashMap<>();
        described.forEach((id, p) -> {
            if (p.carton() != null) {
                out.put(id, p.carton());
            }
        });
        return out;
    }

    /** The type as the solver sees it, with {@code available} vehicles of it (BR-12). */
    private static VehicleSpec spec(VehicleTypeJpaEntity t, int available) {
        return new VehicleSpec(t.getId(), t.getCode(), VehicleKind.valueOf(t.getKind()), t.getInnerLengthMm(),
                t.getInnerWidthMm(), t.getInnerHeightMm(), t.getMaxPayloadKg(), available,
                t.getGussetMm(), t.getDoorWidthMm(), t.getDoorHeightMm());
    }

    private static Map<String, Object> meta(LoadPlanMeta m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("algorithm", m.algorithm());
        out.put("minVehicles", m.minVehicles());
        out.put("setsTotal", m.setsTotal());
        out.put("budgetExhausted", m.budgetExhausted());
        out.put("elapsedMillis", m.elapsedMillis());
        out.put("bestFoundMillis", m.bestFoundMillis());
        out.put("kitWarnings", m.kitWarnings().stream().map(w -> w.type() + ":" + w.kitName()).toList());
        return out;
    }

    /** Any mode of 09 §4.2 (WF4-LP-MODES); none named: SINGLE_TYPE, the docs' default "Một loại". */
    private static SelectionMode mode(String raw) {
        if (raw == null || raw.isBlank()) {
            return SelectionMode.SINGLE_TYPE;
        }
        try {
            return SelectionMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid selection mode",
                    List.of(new FieldError("selectionMode",
                            "SINGLE_TYPE, FEWEST_VEHICLES, KEEP_LINES, PRIORITY_FILL or OVER_CAPACITY",
                            "LOAD_PLAN_MODE_INVALID")));
        }
    }

    private static LoadPlanStatus status(String raw) {
        try {
            return LoadPlanStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid status",
                    List.of(new FieldError("status", "DRAFT, PLANNED, CONFIRMED, DISPATCHED or CANCELLED",
                            "LOAD_PLAN_STATUS_INVALID")));
        }
    }

    private static ParcelView parcelView(LoadPlanParcels.Parcel p, Integer seq, String unplacedReason) {
        return parcelView(p, seq, unplacedReason, false);
    }

    private static ParcelView parcelView(LoadPlanParcels.Parcel p, Integer seq, String unplacedReason, boolean fill) {
        CargoPackage c = p.carton();
        return new ParcelView(p.packageId(), p.row().getLabelCode(), p.row().getShipmentId(),
                p.shipment() == null ? null : p.shipment().getCode(), p.partName(), c == null ? 0 : c.lengthMm(),
                c == null ? 0 : c.widthMm(), c == null ? 0 : c.heightMm(), p.row().getWeightKg(), p.row().isRotatable(),
                seq, unplacedReason, p.orderLineId(), fill, p.productName(), p.row().getLpn());
    }

    private PlanDetail detail(LoadPlanJpaEntity header, LoadPlan plan) {
        return detail(header, plan, null, header.getSolverMeta());
    }

    /**
     * The plan as the screens show it. {@code known}: the plan's parcels when the caller already described them, which
     * marks a preview (XEP-THU): it shows them as its search saw them, not as the rows read now say (a carton re-measured
     * in a trial that was rolled back is not in the rows), and it has no dispatch load - it is a plan never stored; null
     * reads the parcels and the loads. {@code solverMeta} is shown as the plan's own (a preview's is its answer's, not
     * the header's).
     */
    private PlanDetail detail(LoadPlanJpaEntity header, LoadPlan plan, Map<UUID, LoadPlanParcels.Parcel> known,
                              Map<String, Object> solverMeta) {
        boolean cancelled = plan.status() == LoadPlanStatus.CANCELLED;
        List<LoadPlan.Member> shown = plan.members().stream().filter(m -> m.active()
                || cancelled && m.releaseReason() == LoadPlanReleaseReason.PLAN_CANCELLED).toList();
        Map<UUID, Integer> seqOf = new HashMap<>();
        Map<Integer, Integer> countOf = new HashMap<>();
        for (LoadPlan.Vehicle v : plan.activeVehicles()) {
            v.placements().forEach(p -> seqOf.put(p.packageId(), v.seq()));
            countOf.put(v.seq(), v.placements().size());
        }
        Map<UUID, LoadPlanParcels.Parcel> described = known != null ? known
                : parcels.of(shown.stream().map(LoadPlan.Member::packageId).toList());
        List<ParcelView> parcelViews = new ArrayList<>();
        Map<UUID, int[]> perShipment = new LinkedHashMap<>();
        for (LoadPlan.Member m : shown) {
            LoadPlanParcels.Parcel p = described.get(m.packageId());
            if (p == null) {
                continue;
            }
            parcelViews.add(parcelView(p, seqOf.get(m.packageId()),
                    m.unplacedReason() == null ? null : m.unplacedReason().name(), m.fill()));
            perShipment.computeIfAbsent(m.shipmentId(), k -> new int[1])[0]++;
        }
        Map<UUID, ShipmentJpaEntity> shipmentRows = shipments.findAllById(perShipment.keySet()).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, OrderSummary> orders = parcels.ordersOf(shipmentRows.values());
        List<ShipmentInPlan> shipmentViews = new ArrayList<>();
        Map<UUID, List<UUID>> together = ridingTogether == null ? Map.of()
                : ridingTogether.partnersOf(shipmentRows.values());
        perShipment.forEach((id, n) -> {
            ShipmentJpaEntity s = shipmentRows.get(id);
            OrderSummary order = s == null ? null : orders.get(s.getOrderId());
            shipmentViews.add(new ShipmentInPlan(id, s == null ? null : s.getCode(), s == null ? null : s.getOrderId(),
                    order == null ? null : order.orderNumber(), allowsPartial(order), n[0],
                    together.getOrDefault(id, List.of())));
        });
        Map<UUID, VehicleTypeJpaEntity> typeRows = vehicleTypes.findAllById(plan.vehicleTypeIds()).stream()
                .collect(Collectors.toMap(VehicleTypeJpaEntity::getId, Function.identity()));
        Map<UUID, Integer> fleet = plan.vehicleTypeIds().isEmpty() ? Map.of()
                : availableVehicles.byType(plan.warehouseId());
        List<VehicleTypeChoice> typeViews = plan.vehicleTypeIds().stream().map(typeRows::get).filter(Objects::nonNull)
                .map(t -> new VehicleTypeChoice(t.getId(), t.getCode(), t.getName(), t.getKind(),
                        fleet.getOrDefault(t.getId(), 0), t.getStatus())).toList();
        Map<UUID, DispatchLoadJpaEntity> loadOf = new HashMap<>();
        List<DispatchLoadJpaEntity> allLoads = known != null ? List.of() : loadsOf(plan);
        allLoads.stream().sorted(Comparator.comparing(DispatchLoadJpaEntity::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .forEach(l -> loadOf.merge(l.getLoadPlanVehicleId(), l, (a, b) ->
                        a.getStatus() != LoadStatus.CANCELLED && b.getStatus() == LoadStatus.CANCELLED ? a : b));
        List<VehicleSummary> vehicleViews = plan.activeVehicles().stream().map(v -> {
            DispatchLoadJpaEntity l = loadOf.get(v.id());
            return new VehicleSummary(v.seq(), v.id(), v.spec().typeId(), v.spec().code(),
                    countOf.getOrDefault(v.seq(), 0), v.usedVolumeMm3(), v.usedWeightKg(), v.volumeFillPct(),
                    v.weightFillPct(), l == null ? null : new LoadRef(l.getId(), l.getCode(), l.getStatus().name()),
                    v.needsRecalculation());
        }).toList();
        LoadPlan.Snapshot s = plan.snapshot();
        Acknowledgement ack = s.acknowledgedAt() == null ? null
                : new Acknowledgement(s.acknowledgedAt(), s.acknowledgedBy(), s.acknowledgeNote(),
                        s.acknowledgedBy() == null ? null
                                : identities.displayNames(List.of(s.acknowledgedBy())).get(s.acknowledgedBy()));
        var warehouse = warehouses.findWarehouses(List.of(plan.warehouseId())).get(plan.warehouseId());
        return new PlanDetail(plan.id(), plan.code(), plan.warehouseId(), s.sourceType(), plan.mode().name(),
                plan.status().name(), s.note(), typeViews, shipmentViews, vehicleViews, parcelViews,
                plan.activePackageIds().size(), plan.placedPackageIds().size(), plan.unplacedPackageIds().size(), ack,
                s.calculatedAt(), solverMeta, s.confirmedAt(), s.reopenedAt(), s.reopenReason(),
                s.dispatchedAt(), s.cancelledAt(), s.cancelReason(), header.getCreatedAt(), header.getVersion(),
                plan.cancelReasonCode() == null ? null : plan.cancelReasonCode().name(),
                known != null ? List.of() : pendingUnloads(plan),
                plan.cancelReasonCode() != null || controlledCancelled(allLoads),
                warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                plan.consolidationAllowed());
    }

    /**
     * SCRUM-474: the parcels still to be scanned off the vehicles of this plan that were called off after loading started
     * (every load of the plan, cancelled or not), oldest first - the screen where each is scanned off or confirmed off.
     */
    private List<PendingUnload> pendingUnloads(LoadPlan plan) {
        List<DispatchLoadJpaEntity> vehicleLoads = loadsOf(plan);
        if (vehicleLoads.isEmpty()) {
            return List.of();
        }
        List<DispatchLoadUnloadJpaEntity> pending = loadStore.pendingUnloads(vehicleLoads.stream()
                .map(DispatchLoadJpaEntity::getId).toList());
        if (pending.isEmpty()) {
            return List.of();
        }
        Map<UUID, DispatchLoadJpaEntity> loadById = vehicleLoads.stream()
                .collect(Collectors.toMap(DispatchLoadJpaEntity::getId, Function.identity()));
        Map<UUID, Integer> seqOfVehicle = new HashMap<>();
        plan.vehicles().forEach(v -> seqOfVehicle.put(v.id(), v.seq()));
        Map<UUID, String> labels = packages.findAllById(pending.stream().map(DispatchLoadUnloadJpaEntity::getPackageId)
                .toList()).stream().collect(Collectors.toMap(PackageJpaEntity::getId, PackageJpaEntity::getLabelCode));
        Map<UUID, String> codes = new HashMap<>();
        shipments.findAllById(pending.stream().map(DispatchLoadUnloadJpaEntity::getShipmentId)
                .filter(Objects::nonNull).distinct().toList()).forEach(row -> codes.put(row.getId(), row.getCode()));
        return pending.stream().sorted(Comparator.comparing(DispatchLoadUnloadJpaEntity::getRequestedAt)
                        .thenComparing(u -> labels.getOrDefault(u.getPackageId(), "")))
                .map(u -> {
                    DispatchLoadJpaEntity l = loadById.get(u.getLoadId());
                    return new PendingUnload(u.getLoadId(), l.getCode(), seqOfVehicle.get(l.getLoadPlanVehicleId()),
                            u.getPackageId(), labels.get(u.getPackageId()), u.getShipmentId(),
                            codes.get(u.getShipmentId()), u.getReasonCode() == null ? null : u.getReasonCode().name(),
                            u.getReason(), u.getRequestedAt());
                }).toList();
    }
}
