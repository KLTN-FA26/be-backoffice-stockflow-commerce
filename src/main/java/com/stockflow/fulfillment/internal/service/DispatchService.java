package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.ShippingLabelCode;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.domain.UnloadReasonCode;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadPackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanVehicleJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.warehouse.api.WarehouseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * See {@link Dispatching}. Lock order, as everywhere in fulfillment's dispatch: the load row, then the shipments' rows
 * (id order), then the orders' rows (taken by {@code OrderService}). The order cancellation listener reaches a load only
 * after the pick and before the shipment, and an order with a completed package is never cancelled (decision
 * 2026-10-17), so the two never cross.
 */
@Service
@Transactional
class DispatchService implements Dispatching {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository members;
    private final DispatchLoadPackageJpaRepository loaded;
    private final DispatchLoadStore store;
    private final TripCodes tripCodes;
    private final ShipmentJpaRepository shipments;
    private final com.stockflow.fulfillment.internal.repository.ShipmentLocks locks;
    private final PackageJpaRepository packages;
    private final ParcelContents contents;
    private final PickJpaRepository picks;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final ShipmentTimeline timeline;
    private final ShipmentContext context;
    private final OrderService orders;
    private final WarehouseService warehouses;
    private final IdentityService identities;
    private final PlanVehicles planVehicles;
    private final LeftBehindParcels leftBehind;
    private final com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository milestones;
    private final VehicleRelayout relayouts;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    DispatchService(DispatchLoadJpaRepository loads, DispatchLoadShipmentJpaRepository members,
                    DispatchLoadPackageJpaRepository loaded, DispatchLoadStore store, TripCodes tripCodes,
                    ShipmentJpaRepository shipments, com.stockflow.fulfillment.internal.repository.ShipmentLocks locks,
                    PackageJpaRepository packages,
                    ParcelContents contents, PickJpaRepository picks, VehicleTypeJpaRepository vehicleTypes,
                    ShipmentTimeline timeline, ShipmentContext context, OrderService orders,
                    WarehouseService warehouses,
                    IdentityService identities, PlanVehicles planVehicles, LeftBehindParcels leftBehind,
                    com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository milestones,
                    VehicleRelayout relayouts, TransactionOperations tx, Clock clock) {
        this.loads = loads;
        this.members = members;
        this.loaded = loaded;
        this.store = store;
        this.tripCodes = tripCodes;
        this.shipments = shipments;
        this.locks = locks;
        this.packages = packages;
        this.contents = contents;
        this.picks = picks;
        this.vehicleTypes = vehicleTypes;
        this.timeline = timeline;
        this.context = context;
        this.orders = orders;
        this.warehouses = warehouses;
        this.identities = identities;
        this.planVehicles = planVehicles;
        this.leftBehind = leftBehind;
        this.milestones = milestones;
        this.relayouts = relayouts;
        this.tx = tx;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ reading

    @Override
    @Transactional(readOnly = true)
    public PageResponse<LoadRow> list(UUID warehouseId, String status, String search, int page, int size) {
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
        }
        List<Specification<DispatchLoadJpaEntity>> filters = new ArrayList<>();
        filters.add(WarehouseScope.warehousesIn("warehouseId"));
        if (warehouseId != null) {
            filters.add(Specs.eq("warehouseId", warehouseId));
        }
        if (status != null && !status.isBlank()) {
            filters.add(Specs.eq("status", loadStatus(status)));
        }
        if (search != null && !search.isBlank()) {
            // A trip code typed or scanned in the system's layout with a wrong check digit is refused (BR-24, NC-2c).
            TripCodes.requireCheckDigit(search);
            Specification<DispatchLoadJpaEntity> byCode = Specs.contains("code", search.trim());
            filters.add(byCode.or(Specs.contains("vehiclePlate", search.trim()))
                    .or(Specs.contains("driverName", search.trim()))
                    .or(Specs.contains("waybillNo", search.trim())).or(inPlanCode(search.trim()))
                    .or(onManifestShipment(search.trim(), false)).or(onManifestShipment(search.trim(), true)));
        }
        var found = loads.findAll(Specification.allOf(filters),
                Pages.of(page, size, com.stockflow.common.persistence.SortWhitelist.updatedFirst()));
        Map<UUID, PlanVehicles.VehicleRef> vehicleOf = planVehicles.describe(found.getContent().stream()
                .map(DispatchLoadJpaEntity::getLoadPlanVehicleId).filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<UUID, com.stockflow.warehouse.api.WarehouseView> warehouseById = warehouses.findWarehouses(
                found.getContent().stream().map(DispatchLoadJpaEntity::getWarehouseId).collect(Collectors.toSet()));
        Map<UUID, Integer> expectedOf = members.countParcelsOnLoads(found.getContent().stream()
                .map(DispatchLoadJpaEntity::getId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(DispatchLoadShipmentJpaRepository.LoadParcelCount::getLoadId,
                        c -> (int) c.getParcels()));
        Map<UUID, List<Dispatching.LoadOrder>> ordersOf = ordersOnLoads(found.getContent().stream()
                .map(DispatchLoadJpaEntity::getId).collect(Collectors.toSet()));
        Map<UUID, String> assigners = loadAssignments == null ? Map.of()
                : loadAssignments.assignerNames(found.getContent());
        return Pages.toResponse(found, row -> {
            PlanVehicles.VehicleRef vehicle = row.getLoadPlanVehicleId() == null ? null
                    : vehicleOf.get(row.getLoadPlanVehicleId());
            var warehouse = warehouseById.get(row.getWarehouseId());
            return new LoadRow(row.getId(), row.getCode(), row.getWarehouseId(), row.getStatus().name(),
                    row.getVehiclePlate(), row.getDriverName(), row.getShipmentCount(), row.getPackageCount(),
                    expectedOf.getOrDefault(row.getId(), 0), row.getLoadingStartedAt(), row.getDispatchedAt(), row.getVersion(),
                    vehicle == null ? null : vehicle.loadPlanId(), vehicle == null ? null : vehicle.loadPlanCode(),
                    vehicle == null ? null : vehicle.seq(), row.getWaybillNo(),
                    warehouse == null ? null : warehouse.prefix(), warehouse == null ? null : warehouse.name(),
                    ordersOf.getOrDefault(row.getId(), List.of()), assignmentOf(row, assigners));
        });
    }

    /**
     * The orders on each of these loads, in one query: each order once per load, by order number then id so the list is
     * the same on every call.
     */
    private Map<UUID, List<Dispatching.LoadOrder>> ordersOnLoads(Set<UUID> loadIds) {
        if (loadIds.isEmpty()) {
            return Map.of();
        }
        return members.findOrdersOnLoads(loadIds).stream()
                .sorted(Comparator.comparing(DispatchLoadShipmentJpaRepository.LoadOrder::getOrderNumber,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(DispatchLoadShipmentJpaRepository.LoadOrder::getOrderId))
                .collect(Collectors.groupingBy(DispatchLoadShipmentJpaRepository.LoadOrder::getLoadId,
                        Collectors.mapping(o -> new Dispatching.LoadOrder(o.getOrderId(), o.getOrderNumber()),
                                Collectors.toList())));
    }

    @Override
    @Transactional(readOnly = true)
    public LoadDetail get(UUID loadId) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        DispatchLoad load = store.load(header);
        return detail(header, load).withHandoverWarnings(currentHandoverWarnings(header, load));
    }

    /**
     * The warnings of the handover that hold for a vehicle not handed over yet (kltn-docs 09 section 4.2 step 7, owner
     * decision WF4-A7-WARN; since 04/12/2026 on every read of an assigned vehicle - there is no "start loading" to warn at):
     * the same check against the orders on board, made now and never stored - money collected or a window opened since
     * makes the warning go. Only a vehicle of a load plan is checked. A vehicle that was LOADING before the change is
     * read the same way.
     */
    private List<Dispatching.HandoverWarning> currentHandoverWarnings(DispatchLoadJpaEntity header, DispatchLoad load) {
        if ((load.status() != LoadStatus.ASSIGNED && load.status() != LoadStatus.VEHICLE_BOOKED
                && load.status() != LoadStatus.LOADING) || header.getLoadPlanVehicleId() == null) {
            return List.of();
        }
        List<UUID> onBoard = load.activeShipments();
        Set<UUID> orderIds = onBoard.isEmpty() ? Set.of() : shipments.findByIdIn(onBoard).stream()
                .map(ShipmentJpaEntity::getOrderId).collect(Collectors.toCollection(java.util.TreeSet::new));
        return orderIds.isEmpty() ? List.of() : warningsOf(orders.handoverBlocks(orderIds, clock.instant()));
    }

    private static List<Dispatching.HandoverWarning> warningsOf(List<com.stockflow.order.api.HandoverBlock> blocks) {
        return blocks.stream().map(block -> new Dispatching.HandoverWarning(block.orderId(), block.orderNumber(),
                block.reasonCode(), block.reasonCodes(), block.amountDue(), block.currency(), block.batchSeq(),
                block.windowStart()))
                .toList();
    }

    // ------------------------------------------------------------------ the vehicle

    @Override
    public LoadDetail scan(UUID loadId, UUID givenScanId, String packageCode, CurrentUser actor) {
        UUID scanId = givenScanId == null ? Identifiers.newId() : givenScanId;
        DispatchLoadJpaEntity header = lockLoad(loadId);
        DispatchLoad load = store.load(header);
        String code = packageCode == null ? "" : packageCode.trim();
        Optional<DispatchLoadPackageJpaEntity> recorded = loaded.findByScanId(scanId);
        if (recorded.isPresent()) {
            // A scan id is answered first: the same scan again gets the answer it got, whatever happened since.
            String scannedLabelCode = ShippingLabelCode.parse(code).labelCode();
            boolean same = recorded.get().getLoadId().equals(loadId) && packages.findById(
                    recorded.get().getPackageId()).map(p -> p.getLabelCode().equalsIgnoreCase(code)
                            || p.getLabelCode().equalsIgnoreCase(scannedLabelCode)
                            || code.equalsIgnoreCase(p.getLpn())).orElse(false);
            if (!same) {
                throw new BusinessException(ErrorCode.LOAD_SCAN_ID_CONFLICT,
                        "Scan %s was recorded for another package or load; send a new scanId".formatted(scanId));
            }
            return detail(header, load);
        }
        PackageJpaEntity parcel = parcelScannedForLoading(code);
        // The version of the label the loader scanned: the one in the code, else the latest (owner decision LC-Q5).
        Integer scannedVersion = parcel.getLabelVersion() > 0 ? parcel.getLabelVersion() : null;
        // BR-SEC-002: a parcel of a warehouse the caller is not assigned to is answered as unknown, before a refusal
        // below names its shipment, its status or the load it is on - whether or not it is in a shipment yet, so the
        // warehouse is its task's, which every parcel has.
        if (WarehouseScope.restriction().isPresent()) {
            UUID where = picks.warehouseOfPack(parcel.getPackId()).orElse(null);
            if (where == null || !WarehouseScope.restriction().map(allowed -> allowed.ids().contains(where))
                    .orElse(true)) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package labelled " + code);
            }
        }
        DispatchLoad.ShipmentFacts shipment = null;
        if (parcel.getShipmentId() != null) {
            ShipmentJpaEntity row = shipments.findById(parcel.getShipmentId()).orElseThrow();
            shipment = facts(row, otherLoads(Set.of(row.getId()), loadId).get(row.getId()));
        }
        String parcelElsewhere = loaded.findByPackageIdAndActiveTrue(parcel.getId())
                .filter(l -> !l.getLoadId().equals(loadId))
                .map(l -> loads.findById(l.getLoadId()).map(DispatchLoadJpaEntity::getCode).orElse("?"))
                .orElse(null);
        // SCRUM-474 UNLOAD-DESIGN point 4: a parcel of a vehicle called off stays locked until it is scanned off.
        Map<UUID, UUID> awaitingUnload = store.pendingUnloadLoads(List.of(parcel.getId()));
        if (!awaitingUnload.isEmpty()) {
            String pendingLoadCode = loads.findById(awaitingUnload.get(parcel.getId()))
                    .map(DispatchLoadJpaEntity::getCode).orElse("?");
            throw new BusinessException(ErrorCode.PACKAGE_UNLOAD_PENDING, ("Package %s is still on load %s, which was "
                    + "called off: scan it off there first").formatted(parcel.getLabelCode(),
                    pendingLoadCode), List.of(), Map.of("loadCode", pendingLoadCode));
        }
        // SCRUM-392: a vehicle takes only what its plan placed on it (read: placements change under the plan's lock,
        // and an order cancelled meanwhile finds the parcel on board and asks for it to be unloaded). A load of the
        // parcel shipping that was removed has no plan; it is no longer loading either, and refuses the scan.
        DispatchLoad.Placement placement = header.getLoadPlanVehicleId() == null ? null
                : planVehicles.placement(planVehicles.read(header), parcel.getId());
        if (load.scan(scanId, new DispatchLoad.ParcelFacts(parcel.getId(), parcel.getLabelCode(), parcel.getStatus(),
                shipment, parcelElsewhere, placement, parcel.getLabelVersion(), scannedVersion), actor.userId(),
                clock.instant())) {
            // Scanning no longer locks the order (decision 04/12/2026, LC-HUY / LC-SAUXEP): an order is cancelled or its
            // address changed until the first vehicle carrying it is handed over (Order#recordGoodsLeft). This call
            // stays only for the loads that were scanned before the change.
            header = store.save(load, header);
        }
        return detail(header, load);
    }

    @Override
    public LoadDetail unscan(UUID loadId, UUID packageId, CurrentUser actor) {
        DispatchLoadJpaEntity header = lockLoad(loadId);
        DispatchLoad load = store.load(header);
        if (load.unscan(packageId, actor.userId(), clock.instant())) {
            header = store.save(load, header);
        }
        return detail(header, load);
    }

    // ------------------------------------------------------------------ the signature

    @Override
    public LoadDetail handOver(UUID loadId, Handover request, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        if (locked.plan() == null) {
            // A load of the parcel shipping that was removed (V20261108000400): dispatched or cancelled, history only.
            if (locked.load().status().hasLeft()) {
                return detail(locked.header(), locked.load());
            }
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, "Load %s is %s and cannot be handed over"
                    .formatted(locked.load().code(), locked.load().status()));
        }
        return handOverVehicle(locked, request, actor);
    }

    /**
     * One shipment leaves: the order is told in this transaction (A1) - which units, and what the customer may read of
     * it; the shipment takes its load.
     *
     * <p>A shipment whose parcels record no contents (packed before #136; V20261021000300 made its shipment) leaves as
     * the whole order ({@code OrderService.markShipped}), as long as the order records no shipment: it is then marked
     * {@code wholeOrderHandover}, and its outcomes are the order's own.</p>
     */
    private void handOver(ShipmentJpaEntity row, UUID loadId, String loadCode,
                          List<ShipmentHandover.Line> lines, List<ShipmentHandover.Line> leavingWith, int parcels,
                          UUID by, Instant at) {
        Shipment shipment = row.toDomain();
        boolean wholeOrder = lines.isEmpty();
        OrderSummary order;
        try {
            if (wholeOrder) {
                order = orders.markShipped(row.getOrderId(), at, by);
            } else {
                // WF-05 fix plan, section 2: a shipment whose task picked a returned shipment's goods again tells the
                // order which delivery failure case it delivers.
                UUID redeliveryCase = row.getPackId() == null ? null
                        : picks.redeliveryCaseOfPack(row.getPackId()).orElse(null);
                order = orders.recordHandover(row.getOrderId(), new ShipmentHandover(row.getId(), lines, at, by,
                        new ShipmentHandover.Carriage(row.getCode(), parcels), leavingWith,
                        redeliveryCase));
            }
            shipment.handOver(loadId, wholeOrder, by, at);
        } catch (BusinessException refused) {
            // The order's refusal, naming the shipment; its code, message and fields kept.
            List<com.stockflow.common.api.FieldError> fields = new ArrayList<>(refused.fieldErrors());
            fields.add(com.stockflow.common.api.FieldError.of("shipmentCode", row.getCode()));
            String why = refused.getMessage() != null && refused.getMessage().contains(row.getCode())
                    ? refused.getMessage() : "Shipment %s: %s".formatted(row.getCode(), refused.getMessage());
            BusinessException named = new BusinessException(refused.errorCode(), why, fields);
            named.initCause(refused);
            throw named;
        }
        row.apply(shipment);
        shipments.saveAndFlush(row);
        timeline.record(shipment, ShipmentStatus.READY_TO_DISPATCH, order, null, loadCode);
    }

    /**
     * The parcel a loader scanned: a repack parcel by its label code, or a shipping carton by its LPN - the code its
     * shipping label prints (team plan 4C-6, kltn-docs 08 §4.3 step 6) - the newest labelled carton of that LPN.
     * Unloading uses it as it always has (owner decision: unloading is not changed by the label codes).
     */
    private PackageJpaEntity parcelScanned(String code) {
        String upper = code.toUpperCase(Locale.ROOT);
        return packages.findByLabelCode(code)
                .or(() -> packages.findByLabelCode(upper))
                .or(() -> packages.findLabeledByLpn(upper).stream().findFirst())
                .orElseThrow(() -> new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package labelled " + code));
    }

    /**
     * The parcel a loader scanned (owner decisions LC-MA, LC-REPRINT-XE, LC-Q5): a shipping carton by the code on its
     * shipping label, {@code <label code>-V<version>} - without the version it means the latest. Refused: the LPN, which
     * says to scan the label ({@code LOAD_SCAN_NEEDS_SHIPPING_LABEL}); the label of a carton removed
     * ({@code LABEL_CARTON_REMOVED}); a carton labelled the old way ({@code LABEL_REPRINT_NEEDED}); an older version
     * ({@code LABEL_VOIDED}, naming the current one). A repack parcel is still found by its label code, as before.
     */
    private PackageJpaEntity parcelScannedForLoading(String code) {
        ShippingLabelCode.Parsed parsed = ShippingLabelCode.parse(code);
        PackageJpaEntity byLabel = packages.findByLabelCode(parsed.labelCode()).orElse(null);
        if (byLabel != null) {
            if (!byLabel.isCarton()) {
                return byLabel;
            }
            requireScope(byLabel, code);
            if (byLabel.getStatus() == PackageStatus.REMOVED) {
                throw new BusinessException(ErrorCode.LABEL_CARTON_REMOVED,
                        "The carton of label %s was removed from its order".formatted(code));
            }
            if (byLabel.isLegacyLabel()) {
                throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED,
                        "Carton %s was labelled the old way: print its label again first".formatted(byLabel.getLpn()));
            }
            if (parsed.version() != null && parsed.version() > byLabel.getLabelVersion()) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package labelled " + code);
            }
            if (parsed.version() != null && parsed.version() < byLabel.getLabelVersion()) {
                throw new BusinessException(ErrorCode.LABEL_VOIDED, ("Label %s was replaced by version %d: scan the "
                        + "newest label").formatted(code, byLabel.getLabelVersion()), List.of(),
                        Map.of("currentVersion", byLabel.getLabelVersion()));
            }
            if (byLabel.getLabelVersion() == 0) {
                throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                        "Carton %s has no shipping label yet".formatted(byLabel.getLpn()));
            }
            return byLabel;
        }
        String upper = code.toUpperCase(Locale.ROOT);
        PackageJpaEntity byLpn = packages.findLabeledByLpn(upper).stream().findFirst().orElse(null);
        if (byLpn != null) {
            requireScope(byLpn, code);
            throw byLpn.isLegacyLabel()
                    ? new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED,
                            "Carton %s was labelled the old way: print its label again first".formatted(upper))
                    : new BusinessException(ErrorCode.LOAD_SCAN_NEEDS_SHIPPING_LABEL,
                            "%s is a carton's LPN: scan the code on its shipping label".formatted(upper));
        }
        PackageJpaEntity unlabelled = packages.findUnlabeledByLpn(upper).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package labelled " + code));
        requireScope(unlabelled, code);
        throw new BusinessException(ErrorCode.PACKAGE_NOT_READY,
                "Carton %s is %s; finish Carton Check before loading".formatted(code, unlabelled.getStatus()),
                List.of(), Map.of("packageStatus", unlabelled.getStatus().name()));
    }

    /** The same warehouse boundary for every refusal that names a parcel: one of another warehouse is unknown. */
    private void requireScope(PackageJpaEntity parcel, String code) {
        if (WarehouseScope.restriction().isPresent()) {
            UUID where = picks.warehouseOfPack(parcel.getPackId()).orElse(null);
            if (where == null || !WarehouseScope.restriction().orElseThrow().ids().contains(where)) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package labelled " + code);
            }
        }
    }

    /**
     * Per shipment, the units of each order line in its shipping parcels (08 BR-01): a labelled carton's pick line, a
     * sealed repack parcel's {@code package_line} ({@link ParcelContents}).
     */
    private Map<UUID, List<ShipmentHandover.Line>> linesOf(List<PackageJpaEntity> sealed) {
        if (sealed.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> shipmentOf = sealed.stream().collect(Collectors.toMap(PackageJpaEntity::getId,
                PackageJpaEntity::getShipmentId));
        Map<UUID, Map<UUID, Integer>> totals = new HashMap<>();
        for (ParcelContents.Line line : contents.of(shipmentOf.keySet())) {
            totals.computeIfAbsent(shipmentOf.get(line.packageId()), id -> new LinkedHashMap<>())
                    .merge(line.orderLineId(), line.quantity(), Integer::sum);
        }
        Map<UUID, List<ShipmentHandover.Line>> result = new HashMap<>();
        totals.forEach((shipment, lines) -> result.put(shipment, lines.entrySet().stream()
                .map(e -> new ShipmentHandover.Line(e.getKey(), e.getValue())).toList()));
        return result;
    }

    // ------------------------------------------------------------------ the vehicle's life (SCRUM-392)

    /** A load locked for a change, with its plan's row locked first when it is a plan's vehicle. */
    private record Locked(DispatchLoadJpaEntity header, DispatchLoad load, PlanVehicles.PlanOfLoad plan) { }

    /**
     * The load's row lock - for a load plan's vehicle, after the plan's row lock (the order {@code LoadPlanService}
     * takes them in: reopening or cancelling the plan and an order cancelled out of it cannot interleave with a
     * booking, the start of loading or a signature - BR-14).
     */
    private Locked lockForChange(UUID loadId) {
        // A projection, not the entity: the row lock below must read the load fresh (two dispatchers signing at once).
        DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(key.getWarehouseId());
        PlanVehicles.PlanOfLoad plan = key.getLoadPlanVehicleId() == null ? null
                : planVehicles.lock(key.getLoadPlanVehicleId());
        DispatchLoadJpaEntity header = lockLoad(loadId);
        return new Locked(header, store.load(header), plan);
    }

    // ------------------------------------------------------------------ the vehicle and driver (XR-2)

    @Override
    @Transactional(readOnly = true)
    public AssignmentOptions assignmentOptions(UUID loadId) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        PlanVehicles.PlanOfLoad ctx = header.getLoadPlanVehicleId() == null ? null : planVehicles.read(header);
        VehicleView type = vehicleOf(ctx);
        LoadAssignments assignments = loadAssignments();
        return new AssignmentOptions(type,
                assignments.vehicles(header, type == null ? null : type.typeId()).stream()
                        .map(v -> new VehicleOption(v.vehicleId(), v.plate(), v.status(), v.busyLoadId(),
                                v.busyLoadCode())).toList(),
                assignments.drivers(header).stream()
                        .map(d -> new DriverOption(d.userId(), d.name(), d.phone(), d.licenseClass(), d.busyLoadId(),
                                d.busyLoadCode())).toList());
    }

    /**
     * 09 §4.2 step 6 (BR-42, BR-49): under the plan's and the trip's locks, the version the dispatcher saw, the plan
     * confirmed, the crew eligible and free, then the trip assigned and its history written. A vehicle or a driver taken
     * by another trip between the check and the write meets {@code uk_dispatch_load_*_on_trip}: the same 409.
     */
    @Override
    public LoadDetail assign(UUID loadId, AssignmentRequest request, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        DispatchLoadJpaEntity header = locked.header();
        requireVersion(load, header, request.version());
        if (locked.plan() == null || locked.plan().vehicle() == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is no vehicle of a load plan: "
                    + "nothing is assigned to it").formatted(load.code()));
        }
        if (load.status() != LoadStatus.PLANNED && load.status() != LoadStatus.ASSIGNED) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: a vehicle and a driver are "
                    + "assigned to a planned or assigned trip").formatted(load.code(), load.status()));
        }
        PlanVehicles.requireConfirmed(locked.plan());
        DispatchLoad.Crew crew = loadAssignments().requireEligible(header, locked.plan().vehicle().spec().typeId(),
                request.vehicleId(), request.driverUserId());
        if (load.assign(crew, request.note(), actor.userId(), clock.instant())) {
            header = onTrip(() -> store.save(load, locked.header()));
            log.info("Load {} assigned vehicle {} and driver {}", load.code(), crew.vehiclePlate(),
                    crew.driverUserId());
        }
        return detail(header, load);
    }

    @Override
    public LoadDetail unassign(UUID loadId, UnassignmentRequest request, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        DispatchLoadJpaEntity header = locked.header();
        requireVersion(load, header, request.version());
        if (load.unassign(request.reason(), actor.userId(), clock.instant())) {
            header = store.save(load, header);
            log.info("Load {}: vehicle and driver unassigned ({})", load.code(), LogSafe.text(request.reason()));
        }
        return detail(header, load);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AssignmentEntry> assignments(UUID loadId) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        return loadAssignments().history(loadId).stream().map(e -> new AssignmentEntry(e.id(), e.action(),
                e.vehicleId(), e.vehiclePlate(), e.driverUserId(), e.driverName(), e.driverPhone(), e.note(),
                e.reason(), e.actedBy(), e.actedByName(), e.actedAt())).toList();
    }

    /** The trip as the dispatcher saw it, or {@code OPTIMISTIC_LOCK}. */
    private static void requireVersion(DispatchLoad load, DispatchLoadJpaEntity header, Long version) {
        if (version == null || version != header.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Load %s changed since version %s (now %d): "
                    .formatted(load.code(), version, header.getVersion()) + "look at the trip again");
        }
    }

    /**
     * Saves through {@code save}; a vehicle or a driver taken by another trip meanwhile meets
     * {@code uk_dispatch_load_*_on_trip}: the 409 the check gives, not an integrity error.
     */
    private static DispatchLoadJpaEntity onTrip(java.util.function.Supplier<DispatchLoadJpaEntity> save) {
        try {
            return save.get();
        } catch (org.springframework.dao.DataIntegrityViolationException raced) {
            String message = raced.getMostSpecificCause().getMessage();
            if (message != null && message.contains("\"uk_dispatch_load_vehicle_on_trip\"")) {
                throw new BusinessException(ErrorCode.LOAD_VEHICLE_BUSY, "Another trip took the vehicle meanwhile");
            }
            if (message != null && message.contains("\"uk_dispatch_load_driver_on_trip\"")) {
                throw new BusinessException(ErrorCode.LOAD_DRIVER_BUSY, "Another trip took the driver meanwhile");
            }
            throw raced;
        }
    }

    private LoadAssignments loadAssignments;

    /** Setter-injected, as {@link #handoverDocuments}: the constructor is the one the unit tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void loadAssignments(LoadAssignments loadAssignments) {
        this.loadAssignments = loadAssignments;
    }

    private LoadAssignments loadAssignments() {
        return Objects.requireNonNull(loadAssignments, "the trip assignments are not wired");
    }

    /** The trip's assignment as the screens show it; null when it has none. */
    private static AssignmentView assignmentOf(DispatchLoadJpaEntity row, Map<UUID, String> names) {
        if (row.getVehicleId() == null) {
            return null;
        }
        return new AssignmentView(row.getVehicleId(), row.getVehiclePlate(), row.getDriverUserId(), row.getDriverName(),
                row.getDriverPhone(), row.getAssignedAt(), row.getAssignedBy(), names.get(row.getAssignedBy()),
                row.getAssignmentNote());
    }

    /** GT-16: through the driver's own path ({@link TripJourneys}), recorded on the driver's behalf. */
    @Override
    public LoadDetail recordTrackingMilestone(UUID loadId, TrackingMilestoneEntry entry, CurrentUser actor) {
        TripJourneys.Tapped tapped = Objects.requireNonNull(journeys, "the trip journeys are not wired").tap(loadId,
                com.stockflow.fulfillment.internal.domain.Journey.Milestone.tapped(entry.milestone()),
                entry.shipmentId(), entry.version(), entry.note(), TripJourneys.Tapper.ON_BEHALF, actor);
        return detail(tapped.header(), tapped.load());
    }

    private TripJourneys journeys;

    /** Setter-injected, as {@link #loadAssignments}: the constructor is the one the unit tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void journeys(TripJourneys journeys) {
        this.journeys = journeys;
    }

    @Override
    public LoadDetail startLoading(UUID loadId, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        if (locked.plan() != null && load.status() != LoadStatus.LOADING) {
            PlanVehicles.requireConfirmed(locked.plan());
        }
        DispatchLoadJpaEntity header = locked.header();
        Instant now = clock.instant();
        // 4B-8: the orders found unable to leave, answered with the load so the warehouse sees them now (08 BR-11).
        List<Dispatching.HandoverWarning> warnings = List.of();
        if (load.status() != LoadStatus.LOADING && locked.plan() != null) {
            requirePlanCarriesTheRest(locked.plan().plan(), load.activeShipments());
            List<UUID> onBoard = load.activeShipments();
            Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(planShipments(locked.plan().plan(), onBoard))
                    .stream().collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
            // 4B-8 (17 §4.4 step 17, 08 BR-11): loading goes ahead, but the orders that may not leave yet are named now -
            // the handover will refuse the vehicle until they may (09 BR-18).
            Set<UUID> orderIds = onBoard.stream().map(rows::get).filter(Objects::nonNull)
                    .map(ShipmentJpaEntity::getOrderId).collect(Collectors.toCollection(java.util.TreeSet::new));
            List<com.stockflow.order.api.HandoverBlock> blocks = orderIds.isEmpty() ? List.of()
                    : orders.handoverBlocks(orderIds, now);
            blocks.forEach(block -> log.warn("Load {}: order {} may not be handed over yet ({}, {} {} due)",
                    load.code(), block.orderNumber(), block.reasonCode(),
                    block.amountDue().stripTrailingZeros().toPlainString(), block.currency()));
            warnings = warningsOf(blocks);
        }
        if (load.startLoading(actor.userId(), now)) {
            header = store.save(load, header);
            if (locked.plan() != null) {
                // Decision 2 (review of #162): left-behind parcels split off at the point of no return (BR-14).
                leftBehind.splitOff(locked.plan().plan(), actor.userId(), now);
            }
            log.info("Load {}: loading started (plan {} locked, BR-14)", load.code(),
                    locked.plan() == null ? null : locked.plan().plan().code());
        }
        return detail(header, load).withHandoverWarnings(warnings);
    }

    /** The shipments of the plan's placed parcels, with {@code also}. */
    private static Set<UUID> planShipments(LoadPlan plan, List<UUID> also) {
        Set<UUID> placed = plan.placedPackageIds();
        Set<UUID> out = new HashSet<>(also);
        plan.members().stream().filter(m -> m.active() && placed.contains(m.packageId()))
                .forEach(m -> out.add(m.shipmentId()));
        return out;
    }

    @Override
    public LoadDetail unload(UUID loadId, String packageCode, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        String code = packageCode == null ? "" : packageCode.trim();
        PackageJpaEntity parcel = parcelScanned(code);
        Instant now = clock.instant();
        boolean changed = locked.load().confirmUnload(parcel.getId(), parcel.getLabelCode(), actor.userId(), now);
        return finishUnload(locked, parcel, changed, "scanned off", now, actor.userId());
    }

    @Override
    public LoadDetail overrideUnload(UUID loadId, UUID packageId, String note, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        PackageJpaEntity parcel = packages.findById(packageId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PACKAGE_NOT_FOUND, "No package " + packageId));
        Instant now = clock.instant();
        boolean changed = locked.load().confirmUnloadWithoutScan(parcel.getId(), parcel.getLabelCode(), note,
                actor.userId(), now);
        return finishUnload(locked, parcel, changed, "confirmed off without a scan (label damaged)", now,
                actor.userId());
    }

    /** What follows a parcel coming off: save, call the vehicle off when empty, complete the plan when that was the last. */
    private LoadDetail finishUnload(Locked locked, PackageJpaEntity parcel, boolean changed, String how, Instant now,
                                    UUID by) {
        DispatchLoad load = locked.load();
        DispatchLoadJpaEntity header = locked.header();
        if (changed) {
            boolean calledOff = PlanVehicles.callOffIfEmpty(load, now);
            header = store.save(load, header);
            log.info("Load {}: package {} unloaded ({}){}", load.code(), parcel.getLabelCode(), how,
                    calledOff ? "; nothing left, the load is called off" : "");
            if (calledOff && locked.plan() != null) {
                planVehicles.completeIfDispatched(locked.plan().header(), locked.plan().plan(), now, by);
            }
        }
        return detail(header, load);
    }

    /**
     * What a controlled cancel taking shipments off the vehicle decided before the search ran: the shipments, the plan
     * version it was read at, and the search's inputs (null when the vehicle keeps nothing).
     */
    private record Removal(Set<UUID> shipments, long planVersion, VehicleRelayout.Inputs inputs) { }

    /**
     * SOLVER-TX, as {@code LoadPlanService.recalculateVehicle}: with shipments to take off, the vehicle's kept parcels
     * are read in a short transaction, laid out again with none held (the search takes seconds), and the cancel is
     * written in a second transaction that checks the plan did not change meanwhile ({@code OPTIMISTIC_LOCK}).
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ControlledCancelResult cancelControlled(UUID loadId, UnloadReasonCode code, String note,
                                                  Collection<UUID> removedShipmentIds, CurrentUser actor) {
        Set<UUID> removed = removedShipmentIds == null ? Set.of() : new LinkedHashSet<>(removedShipmentIds);
        Removal removal = removed.isEmpty() ? null : tx.execute(status -> removal(loadId, removed));
        LoadPlanResult relayout = removal == null || removal.inputs() == null ? null
                : relayouts.solve(removal.inputs().request());
        return tx.execute(status -> cancelControlled(loadId, code, note, removal, relayout, actor));
    }

    /**
     * 09 §4.2 step 9, BR-09: what may come off and what the vehicle keeps. Each shipment is on this vehicle's manifest and
     * has no parcel on another vehicle of the plan - a shipment leaves whole. A load that is not being loaded, or is no
     * plan's vehicle, is left to the cancel's own refusal (or its replay).
     */
    private Removal removal(UUID loadId, Set<UUID> removed) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        DispatchLoad load = store.load(header);
        if (load.status() != LoadStatus.LOADING || header.getLoadPlanVehicleId() == null) {
            return null;
        }
        PlanVehicles.PlanOfLoad ctx = planVehicles.read(header);
        if (ctx.vehicle() == null || !ctx.vehicle().active()) {
            return null;
        }
        return planRemoval(load, ctx, removed, "removedShipmentIds");
    }

    /**
     * The shared part of taking shipments off a vehicle, read in the caller's transaction: each shipment is on the
     * vehicle's manifest and has no parcel on another vehicle of the plan, and the kept parcels are the inputs of the
     * vehicle's new layout (none when it keeps nothing). {@code field} names the request field a refusal points at.
     */
    private Removal planRemoval(DispatchLoad load, PlanVehicles.PlanOfLoad ctx, Set<UUID> removed, String field) {
        requireOnManifest(load, removed, field);
        Set<UUID> here = ctx.placedHere();
        Set<UUID> kept = new LinkedHashSet<>();
        for (LoadPlan.Member m : ctx.plan().members()) {
            if (!m.active() || !removed.contains(m.shipmentId())) {
                continue;
            }
            if (!here.contains(m.packageId())) {
                throw new BusinessException(ErrorCode.LOAD_REMOVAL_SPLITS_SHIPMENT, ("A shipment taken off load %s has "
                        + "parcels on another vehicle of load plan %s: it leaves the plan whole or not at all")
                        .formatted(load.code(), ctx.plan().code()), List.of(FieldError.of(field,
                        shipments.codeOf(m.shipmentId()).orElse(m.shipmentId().toString()))));
            }
        }
        for (LoadPlan.Member m : ctx.plan().members()) {
            if (m.active() && here.contains(m.packageId()) && !removed.contains(m.shipmentId())) {
                kept.add(m.packageId());
            }
        }
        return new Removal(Set.copyOf(removed), ctx.header().getVersion(),
                kept.isEmpty() ? null : relayouts.inputs(ctx.vehicle(), kept));
    }

    /** Each shipment to take off is on the vehicle's manifest. */
    private static void requireOnManifest(DispatchLoad load, Set<UUID> removed) {
        requireOnManifest(load, removed, "removedShipmentIds");
    }

    private static void requireOnManifest(DispatchLoad load, Set<UUID> removed, String field) {
        List<UUID> onManifest = load.activeShipments();
        List<FieldError> problems = removed.stream().filter(id -> !onManifest.contains(id))
                .map(id -> new FieldError(field, id + " is not on this vehicle's manifest",
                        "SHIPMENT_NOT_FOR_LOAD")).toList();
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Only shipments on load %s are taken off it")
                    .formatted(load.code()), problems);
        }
    }

    private ControlledCancelResult cancelControlled(UUID loadId, UnloadReasonCode code, String note, Removal removal,
                                                    LoadPlanResult relayout, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        PlanVehicles.PlanOfLoad ctx = locked.plan();
        if (ctx == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s and is no vehicle of a load "
                    + "plan: it cannot be cancelled under control").formatted(load.code(), load.status()));
        }
        DispatchLoadJpaEntity header = locked.header();
        if (load.status() == LoadStatus.CANCELLED && load.cancelReasonCode() == null) {
            // Called off by another path (dropped, auto-cancel): nothing to answer "as it is" - a replay only
            // makes sense after a controlled cancel.
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is CANCELLED and was not called "
                    + "off under control").formatted(load.code()));
        }
        if (load.status() != LoadStatus.CANCELLED) {
            PlanVehicles.requireConfirmed(ctx);
        }
        Instant now = clock.instant();
        List<UUID> onManifest = new ArrayList<>(load.activeShipments());
        boolean takingOff = removal != null && load.status() == LoadStatus.LOADING;
        if (takingOff) {
            if (ctx.header().getVersion() != removal.planVersion()) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load plan %s changed while the vehicle's "
                        + "layout was recalculated: try again").formatted(ctx.plan().code()));
            }
            requireOnManifest(load, removal.shipments());
        }
        if (!load.cancelControlled(code, note, actor.userId(), now)) {
            // Called off before: answered as it is, with the vehicle's live load when another took its place.
            DispatchLoadJpaEntity live = ctx.vehicle() == null ? null : planVehicles.liveLoads(ctx.plan())
                    .get(ctx.vehicle().id());
            return new ControlledCancelResult(detail(header, load), live == null ? null
                    : detail(live, store.load(live)));
        }
        header = store.save(load, header);
        log.info("Load {} (vehicle {} of plan {}) cancelled under control ({}: {}): {} parcel(s) to scan off",
                load.code(), ctx.vehicle() == null ? null : ctx.vehicle().seq(), ctx.plan().code(), code,
                LogSafe.text(note.trim()), load.pendingUnloads().size());
        if (takingOff) {
            // 09 §4.2 step 9, BR-14 (decided 2026-11-05): the shipments taken off leave the plan (REMOVED_FROM_VEHICLE)
            // and wait at the dispatch area, their parcels locked until scanned off like every other; the vehicle's new
            // load carries the rest on the recalculated layout, or there is none when nothing is left.
            planVehicles.removeFromVehicle(ctx, removal.shipments(), relayout,
                    removal.inputs() == null ? Map.of() : removal.inputs().cartons(), now);
            onManifest.removeAll(removal.shipments());
            requireRestOfOrdersCarried(ctx.plan(), removal.shipments());
        }
        if (onManifest.isEmpty()) {
            // Nothing left to carry (every order on it was cancelled; only parcels to scan off remain): no replacement,
            // as when the system calls an emptied vehicle off. It must not hold the plan back (BR-15): the plan is
            // DISPATCHED if every other vehicle left.
            boolean planDone = planVehicles.completeIfDispatched(ctx.header(), ctx.plan(), now, actor.userId());
            log.info("Load {}: no shipment left on its manifest, no replacement{}", load.code(),
                    planDone ? "; plan dispatched" : "");
            return new ControlledCancelResult(detail(header, load), null);
        }
        DispatchLoadJpaEntity replacementHeader = openReplacement(ctx, load, onManifest, actor.userId(), now);
        return new ControlledCancelResult(detail(header, load), detail(replacementHeader,
                store.load(replacementHeader)));
    }

    /**
     * "Gỡ lô khỏi xe" (09 BR-40, XUAT5-GOLO) - SOLVER-TX as {@link #cancelControlled(UUID, UnloadReasonCode, String,
     * Collection, CurrentUser)}: what may come off is read in a short transaction, the vehicle's kept parcels are laid
     * out again with none held (the search takes seconds), and the removal is written in a second transaction that checks
     * the load and the plan did not change meanwhile ({@code OPTIMISTIC_LOCK}).
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public LoadDetail removeShipments(UUID loadId, ShipmentRemoval request, CurrentUser actor) {
        Set<UUID> removed = new LinkedHashSet<>(request.shipmentIds());
        Removal removal = tx.execute(status -> removalFromBookedVehicle(loadId, removed));
        LoadPlanResult relayout = removal.inputs() == null ? null : relayouts.solve(removal.inputs().request());
        return tx.execute(status -> removeShipments(loadId, request.expectedVersion(), removal, relayout,
                request.note(), actor));
    }

    /**
     * Step 1 of "Gỡ lô khỏi xe": the load exists and is the caller's warehouse's, is assigned and is the vehicle of a
     * confirmed plan; each shipment is on its manifest, none shares a parcel with another vehicle, and not every shipment
     * of the vehicle is taken off (that is "Bỏ phân xe" or "Bỏ xe khỏi kế hoạch").
     */
    private Removal removalFromBookedVehicle(UUID loadId, Set<UUID> removed) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        DispatchLoad load = store.load(header);
        requireAssignedForRemoval(load, header.getLoadPlanVehicleId() != null);
        PlanVehicles.PlanOfLoad ctx = planVehicles.read(header);
        if (ctx.vehicle() == null || !ctx.vehicle().active()) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_PLAN_TRANSITION, ("Load %s belongs to a vehicle that is "
                    + "no longer part of its plan").formatted(load.code()));
        }
        PlanVehicles.requireConfirmed(ctx);
        requireOnManifest(load, removed, "shipmentIds");
        if (removed.containsAll(load.activeShipments())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Taking every shipment off load %s would leave "
                    + "the vehicle empty: unassign it or drop it from the plan instead").formatted(load.code()),
                    List.of(FieldError.of("shipmentIds", "not every shipment of the vehicle")));
        }
        return planRemoval(load, ctx, removed, "shipmentIds");
    }

    /**
     * Steps 3 - 4 of "Gỡ lô khỏi xe", under the plan's and the load's locks: the shipments leave the vehicle and the plan
     * (their parcels {@code REMOVED_FROM_VEHICLE}, back at the dispatch area, free for a new plan) and the vehicle keeps the
     * layout laid out for what is left. No cancellation, no replacement load, no unload rows (the vehicle is not being
     * loaded): the load stays ASSIGNED with its vehicle and driver, and its document pack no longer says what it
     * carries.
     */
    private LoadDetail removeShipments(UUID loadId, Long expectedVersion, Removal removal, LoadPlanResult relayout,
                                       String note, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        PlanVehicles.PlanOfLoad ctx = locked.plan();
        requireAssignedForRemoval(load, ctx != null);
        PlanVehicles.requireConfirmed(ctx);
        DispatchLoadJpaEntity header = locked.header();
        if (expectedVersion == null || expectedVersion != header.getVersion()
                || ctx.header().getVersion() != removal.planVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Load %s or its plan %s changed while the "
                    + "vehicle's layout was recalculated: look at the load again and retry").formatted(load.code(),
                    ctx.plan().code()));
        }
        requireOnManifest(load, removal.shipments(), "shipmentIds");
        Instant now = clock.instant();
        planVehicles.removeFromVehicle(ctx, removal.shipments(), relayout,
                removal.inputs() == null ? Map.of() : removal.inputs().cartons(), now);
        String why = note == null || note.isBlank() ? "Taken off the vehicle" : note.strip();
        removal.shipments().forEach(id -> load.withdrawShipment(id, why, now));
        requireRestOfOrdersCarried(ctx.plan(), removal.shipments());
        header = store.save(load, header);
        log.info("Load {}: {} shipment(s) taken off the assigned vehicle ({})", load.code(), removal.shipments().size(),
                LogSafe.text(why));
        return detail(header, load);
    }

    /**
     * "Gỡ lô khỏi xe" (09 BR-40) takes shipments off an ASSIGNED trip of a plan: one not assigned yet is
     * {@code LOAD_NOT_ASSIGNED}, one that left or was cancelled {@code INVALID_LOAD_TRANSITION}.
     */
    private static void requireAssignedForRemoval(DispatchLoad load, boolean ofPlan) {
        if (load.status() == LoadStatus.ASSIGNED && ofPlan) {
            return;
        }
        throw new BusinessException(load.status() == LoadStatus.PLANNED ? ErrorCode.LOAD_NOT_ASSIGNED
                : ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: shipments are taken off an assigned vehicle "
                + "before its handover").formatted(load.code(), load.status()));
    }

    /**
     * BR-13, as at the start of loading: an order that may not ship in parts, a shipment of which was taken off while
     * another stays in the plan, would leave in part - refused ({@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}): take off
     * every shipment of it.
     */
    private void requireRestOfOrdersCarried(LoadPlan plan, Set<UUID> removed) {
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(planShipments(plan, List.copyOf(removed))).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, List<ShipmentHandover.Line>> inPlan = unitsInPlan(plan, rows);
        removed.stream().map(rows::get).filter(Objects::nonNull)
                .collect(Collectors.toMap(ShipmentJpaEntity::getOrderId, Function.identity(), (a, b) -> a,
                        java.util.TreeMap::new))
                .forEach((orderId, row) -> {
                    if (inPlan.containsKey(orderId)) {
                        named(row, () -> orders.requirePlanCarriesTheRest(orderId, inPlan.get(orderId)));
                    }
                });
    }

    @Override
    public LoadDetail removeFromPlan(UUID loadId, UnloadReasonCode code, String note, CurrentUser actor) {
        Locked locked = lockForChange(loadId);
        DispatchLoad load = locked.load();
        PlanVehicles.PlanOfLoad ctx = locked.plan();
        if (ctx == null || ctx.vehicle() == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s and is no vehicle of a load "
                    + "plan: it cannot be dropped from one").formatted(load.code(), load.status()));
        }
        DispatchLoadJpaEntity header = locked.header();
        if (!ctx.vehicle().active()) {
            // Dropped before: answered as it is. A retired vehicle of any other cause is not a drop.
            if (load.status() == LoadStatus.CANCELLED && load.cancelReasonCode() != null) {
                return detail(header, load);
            }
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s belongs to a vehicle that is no "
                    + "longer part of its plan").formatted(load.code()));
        }
        PlanVehicles.requireConfirmed(ctx);
        Instant now = clock.instant();
        // In memory only until saved below: a refusal of the load (not PLANNED, no code or note) or of the plan leaves
        // everything as it was.
        load.dropFromPlan(code, note, actor.userId(), now);
        planVehicles.requireOtherVehiclesLeft(ctx);
        requireNothingLeftSplit(ctx);
        header = store.save(load, header);
        boolean planDone = planVehicles.drop(ctx, now, actor.userId());
        log.info("Load {} (vehicle {} of plan {}) dropped from its plan ({}: {}){}", load.code(), ctx.vehicle().seq(),
                ctx.plan().code(), code, LogSafe.text(note), planDone ? "; plan dispatched" : "");
        return detail(header, load);
    }

    /**
     * UNLOAD-DROP: parcels on this vehicle go back to wait for a new plan only when nothing of theirs left on a vehicle
     * that departed: a shipment with parcels on both, or an order that may not ship in parts with
     * a shipment on a departed vehicle, would be left half gone. 409 {@code LOAD_PLAN_VEHICLE_SHARES_ORDER}.
     */
    private void requireNothingLeftSplit(PlanVehicles.PlanOfLoad ctx) {
        LoadPlan plan = ctx.plan();
        Set<UUID> here = ctx.placedHere();
        Set<UUID> hereShipments = new HashSet<>();
        Set<UUID> elsewhereShipments = new HashSet<>();
        Set<UUID> elsewhere = new HashSet<>(plan.placedPackageIds());
        elsewhere.removeAll(here);
        for (LoadPlan.Member m : plan.members()) {
            if (!m.active()) {
                continue;
            }
            if (here.contains(m.packageId())) {
                hereShipments.add(m.shipmentId());
            } else if (elsewhere.contains(m.packageId())) {
                elsewhereShipments.add(m.shipmentId());
            }
        }
        Set<UUID> shared = new HashSet<>(hereShipments);
        shared.retainAll(elsewhereShipments);
        if (!shared.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_PLAN_VEHICLE_SHARES_ORDER, ("Vehicle %d of load plan %s carries "
                    + "parcels of %d shipment(s) whose other parcels are on a vehicle that left")
                    .formatted(ctx.vehicle().seq(), plan.code(), shared.size()));
        }
        if (hereShipments.isEmpty() || elsewhereShipments.isEmpty()) {
            return;
        }
        Map<UUID, UUID> orderOf = shipments.findByIdIn(hereShipments).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, ShipmentJpaEntity::getOrderId));
        Set<UUID> elsewhereOrders = shipments.findByIdIn(elsewhereShipments).stream()
                .map(ShipmentJpaEntity::getOrderId).collect(Collectors.toSet());
        for (UUID orderId : new java.util.TreeSet<>(orderOf.values())) {
            if (elsewhereOrders.contains(orderId) && !PartialShipments.mayShipInParts(orders.findById(orderId)
                    .orElse(null))) {
                throw new BusinessException(ErrorCode.LOAD_PLAN_VEHICLE_SHARES_ORDER, ("Vehicle %d of load plan %s "
                        + "carries a shipment of an order that may not ship in parts, and another shipment of that "
                        + "order is on a vehicle that left").formatted(ctx.vehicle().seq(), plan.code()));
            }
        }
    }

    /**
     * UNLOAD-DESIGN point 2: the vehicle goes back to PLANNED with the same layout - a new load of the same plan vehicle,
     * with the manifest the called-off load had, to be booked with another truck. The plan's row is locked by the caller;
     * a shipment on the manifest is on no other live trip (BR-56), except, on a plan kept on the legacy LP-3 model,
     * another vehicle of the same plan.
     */
    private DispatchLoadJpaEntity openReplacement(PlanVehicles.PlanOfLoad ctx, DispatchLoad cancelled,
                                                  List<UUID> onManifest, UUID by, Instant at) {
        DispatchLoad replacement = DispatchLoad.planFullTruckload(Identifiers.newId(),
                tripCode(cancelled.warehouseId(), at), Identifiers.newId(), cancelled.warehouseId(),
                cancelled.loadPlanVehicleId());
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(onManifest).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        for (UUID shipmentId : onManifest) {
            ShipmentJpaEntity row = rows.get(shipmentId);
            replacement.addShipment(facts(row, null), by, at);
        }
        return store.insert(replacement);
    }

    /** A new trip code of the warehouse (BR-24): its prefix is the code's warehouse part. */
    private String tripCode(UUID warehouseId, Instant at) {
        String prefix = warehouses.findWarehouse(warehouseId).map(w -> w.prefix())
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        return tripCodes.issue(warehouseId, prefix, at);
    }

    /**
     * 4B-8 (09 BR-18): the vehicle is handed over whole or not at all - while any order on it may not let its goods
     * leave (an installment before delivery of its batch unpaid, its batch's window not open, a hold), the handover is
     * refused before anything is recorded, listing every such order with why and what it owes ({@code details.orders}).
     * Each order is checked again under its own lock as it is handed over.
     */
    private void requireEveryOrderMayLeave(Set<UUID> orderIds, Instant at) {
        if (orderIds.isEmpty()) {
            return;
        }
        List<com.stockflow.order.api.HandoverBlock> blocks = orders.handoverBlocks(orderIds, at);
        if (blocks.isEmpty()) {
            return;
        }
        List<Map<String, Object>> listed = blocks.stream().map(block -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("orderId", block.orderId().toString());
            row.put("orderNumber", block.orderNumber());
            row.put("reasonCode", block.reasonCode());
            row.put("reasonCodes", block.reasonCodes());
            row.put("amountDue", block.amountDue().stripTrailingZeros().toPlainString());
            row.put("currency", block.currency());
            if (block.batchSeq() != null) {
                row.put("deliveryBatchSeq", block.batchSeq());
            }
            if (block.windowStart() != null) {
                row.put("windowStart", block.windowStart().toString());
            }
            return row;
        }).toList();
        throw new BusinessException(ErrorCode.LOAD_HANDOVER_BLOCKED, "The vehicle cannot be handed over: "
                + blocks.stream().map(DispatchService::describeBlock)
                        .collect(Collectors.joining(", ")), List.of(), Map.of("orders", listed));
    }

    /** One order of the refusal message: the amount only when installments are the reason, else why it is held. */
    static String describeBlock(com.stockflow.order.api.HandoverBlock b) {
        if (b.reasonCodes().contains("ORDER_BALANCE_NOT_PAID")) {
            return "%s (ORDER_BALANCE_NOT_PAID, %s %s due)".formatted(b.orderNumber(),
                    b.amountDue().stripTrailingZeros().toPlainString(), b.currency());
        }
        if (b.holdReason() != null) {
            String why = switch (com.stockflow.order.api.HoldReason.valueOf(b.holdReason())) {
                case CREDIT -> "hạn mức công nợ";
                case PAYMENT -> "thanh toán";
                case ADDRESS -> "địa chỉ giao";
                case INVENTORY -> "tồn kho";
                case CUSTOMER -> "chờ khách xác nhận";
                case FRAUD -> "nghi gian lận";
                case DELIVERY_FAILED -> "giao hàng không thành công";
                case OTHER -> "lý do khác";
            };
            return "%s (Đơn đang bị treo: %s)".formatted(b.orderNumber(), why);
        }
        return "%s (%s)".formatted(b.orderNumber(), b.reasonCode());
    }

    /**
     * One vehicle of a load plan handed over (09 §4.2 step 8, BR-15, BR-18, BR-56; decision XUAT4-TICK 04/12/2026): its
     * document pack printed for what it carries now and every document ticked - nobody scans a parcel. Each shipment on
     * it is its own (the confirmation split the others per vehicle, BR-56) and is handed over with it, one shipment at a
     * time (the order told in this transaction, PACK-PARTIAL; the order's shipments still on the plan's other vehicles
     * count as leaving with it). A plan confirmed before BR-56 may still spread a shipment over several vehicles: such a
     * shipment is handed over at its LAST vehicle's confirmation - an order that does not allow partial shipments with
     * all its shipments in the plan at once ({@link #completingAtLastVehicle}). Once every vehicle has left, the plan is
     * DISPATCHED. One transaction, in this order:
     * <ol>
     *   <li>status (assigned, or LOADING from before the change), the version the dispatcher saw, the plan confirmed;</li>
     *   <li>the vehicle's facts: nothing left to scan off, a vehicle and driver assigned (waybill, driver, plate on a
     *       LOADING trip of before), something on the manifest; the assigned driver still eligible;</li>
     *   <li>the print is the latest and still current;</li>
     *   <li>every document of it ticked, no other;</li>
     *   <li>no carton waiting for its label to be printed again;</li>
     *   <li>what "start loading" did: an order that may not ship in parts leaves whole, the vehicle's
     *       {@code loading_started_at} is set (the plan is locked from now, BR-14) and the parcels the plan left behind
     *       become a new shipment - <b>before</b> the shipments are read;</li>
     *   <li>the handover as it always was (orders may let the goods leave, riders, the shipments handed over, the plan),
     *       and the ticks recorded. A refusal here rolls the whole of it back.</li>
     * </ol>
     */
    private LoadDetail handOverVehicle(Locked locked, Handover request, CurrentUser actor) {
        DispatchLoadJpaEntity header = locked.header();
        DispatchLoad load = locked.load();
        PlanVehicles.PlanOfLoad ctx = locked.plan();
        if (load.status().hasLeft()) {
            return detail(header, load);
        }
        // 1.
        if (load.status() != LoadStatus.ASSIGNED && load.status() != LoadStatus.LOADING) {
            throw new BusinessException(load.status() == LoadStatus.PLANNED ? ErrorCode.LOAD_NOT_ASSIGNED
                    : ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s and cannot be handed over: a vehicle and a "
                    + "driver are assigned first").formatted(load.code(), load.status()));
        }
        if (request.version() == null || request.version() != header.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Load %s changed since version %s (now %d): "
                    .formatted(load.code(), request.version(), header.getVersion())
                    + "check the load again before confirming");
        }
        PlanVehicles.requireConfirmed(ctx);
        // 2.
        load.requireReadyToHandOver();
        if (load.status() == LoadStatus.ASSIGNED) {
            // The account may have lost the warehouse, or been stopped, since the assignment (contract P2).
            loadAssignments().requireDriverStillEligible(header);
        }
        Instant now = clock.instant();
        UUID by = actor.userId();
        LoadPlan plan = ctx.plan();
        // 3 - 5.
        HandoverDocuments docs = handoverDocuments();
        HandoverDocuments.Contents contents = docs.contents(header, load, ctx);
        DispatchLoadDocumentPrintJpaEntity print = requirePrintCurrent(docs, contents, request);
        requireEveryDocumentTicked(docs, print, request.confirmedDocuments());
        List<String> reprint = docs.labelsToReprint(contents);
        if (!reprint.isEmpty()) {
            throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED, ("%d carton(s) on load %s have a label to "
                    + "print again: %s").formatted(reprint.size(), load.code(), String.join(", ", reprint)),
                    List.of(), Map.of("labelCodes", reprint));
        }
        // 6. What the vehicle's "start loading" used to do (a vehicle that was LOADING before the change did it then);
        // the trip's loading_started_at is set by DispatchLoad#handOver below.
        if (load.status() == LoadStatus.ASSIGNED) {
            requirePlanCarriesTheRest(plan, load.activeShipments());
            leftBehind.splitOff(plan, by, now);
        }
        // 7.
        Map<UUID, UUID> vehicleOfParcel = new HashMap<>();
        plan.activeVehicles().forEach(v -> v.placements().forEach(p -> vehicleOfParcel.put(p.packageId(), v.id())));
        Map<UUID, Set<UUID>> vehiclesOfShipment = new HashMap<>();
        for (LoadPlan.Member m : plan.members()) {
            UUID vehicle = vehicleOfParcel.get(m.packageId());
            if (m.active() && vehicle != null) {
                vehiclesOfShipment.computeIfAbsent(m.shipmentId(), k -> new HashSet<>()).add(vehicle);
            }
        }
        List<UUID> onManifest = load.activeShipments();
        Set<UUID> involved = new LinkedHashSet<>(onManifest);
        involved.addAll(vehiclesOfShipment.keySet());
        // Every shipment of the orders in the plan, locked in id order before anything is read: another vehicle
        // handed over meanwhile is wholly before or wholly after this one.
        Map<UUID, ShipmentJpaEntity> rows = involved.isEmpty() ? Map.of() : locks.lockOfOrders(locks.ordersOf(involved))
                .stream().collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        for (UUID id : onManifest) {
            ShipmentJpaEntity row = rows.get(id);
            if (row.getStatus() != ShipmentStatus.READY_TO_DISPATCH) {
                throw new BusinessException(ErrorCode.PACKAGE_NOT_READY, "Shipment %s is %s; it cannot leave"
                        .formatted(row.getCode(), row.getStatus()));
            }
        }
        requireEveryOrderMayLeave(onManifest.stream().map(rows::get).filter(Objects::nonNull)
                .map(ShipmentJpaEntity::getOrderId).collect(Collectors.toCollection(java.util.TreeSet::new)), now);
        requireRidersWithTheirBatch(onManifest, rows, vehiclesOfShipment);
        // The parcels the plan placed on this vehicle: what it carries, and what package_count is. Read after the
        // left-behind parcels were split off.
        Set<UUID> placedHere = ctx.placedHere();
        List<PackageJpaEntity> here = placedHere.isEmpty() ? List.of() : packages.findAllById(placedHere).stream()
                .filter(p -> p.getStatus().ships() && p.getShipmentId() != null).toList();
        Map<UUID, Set<UUID>> parcelsByShipment = here.stream().collect(Collectors.groupingBy(
                PackageJpaEntity::getShipmentId, Collectors.mapping(PackageJpaEntity::getId, Collectors.toSet())));
        load.handOver(new DispatchLoad.Handover(request.note()), parcelsByShipment, by, now);

        Map<UUID, List<ShipmentHandover.Line>> unitsInPlan = unitsInPlan(plan, rows);
        // BR-56 (XR-7, 11/12/2026): a plan confirmed since has each shipment on one vehicle - it leaves with that vehicle.
        // A plan confirmed before may spread one over several (the legacy "LP-3" model): it leaves with the last of them.
        boolean legacy = vehiclesOfShipment.values().stream().anyMatch(vehicles -> vehicles.size() > 1);
        Map<UUID, DispatchLoadJpaEntity> live = legacy ? planVehicles.liveLoads(plan) : Map.of();
        UUID thisVehicle = ctx.vehicle().id();
        java.util.function.Predicate<UUID> gone = v -> v.equals(thisVehicle)
                || live.get(v) != null && live.get(v).getStatus().hasLeft();
        Map<UUID, List<ShipmentJpaEntity>> byOrder = new java.util.TreeMap<>();
        vehiclesOfShipment.keySet().stream().map(rows::get).filter(Objects::nonNull)
                .filter(row -> row.getStatus() == ShipmentStatus.READY_TO_DISPATCH)
                .forEach(row -> byOrder.computeIfAbsent(row.getOrderId(), k -> new ArrayList<>()).add(row));
        Set<UUID> ordersOnBoard = onManifest.stream().map(id -> rows.get(id).getOrderId()).collect(Collectors.toSet());
        List<UUID> orderIds = new ArrayList<>(new java.util.TreeSet<>(ordersOnBoard));
        byOrder.keySet().stream().filter(id -> !ordersOnBoard.contains(id)).forEach(orderIds::add);
        Collections.sort(orderIds);
        int handedOver = 0;
        for (UUID orderId : orderIds) {
            List<ShipmentJpaEntity> ofOrder = byOrder.getOrDefault(orderId, List.of());
            OrderSummary order = orders.findById(orderId).orElse(null);
            List<ShipmentJpaEntity> completing = legacy
                    ? completingAtLastVehicle(ofOrder, PartialShipments.mayShipInParts(order), vehiclesOfShipment, gone,
                            thisVehicle)
                    : onManifest.stream().map(rows::get).filter(row -> row.getOrderId().equals(orderId))
                            .collect(Collectors.toCollection(ArrayList::new));
            // BR-56: the order's shipments still waiting on the plan's other vehicles leave with the plan (the order's
            // gate checked that the plan carries the rest, BR-18): an order that may not ship in parts is not "in
            // parts" because its vehicles leave one by one.
            List<ShipmentJpaEntity> restInPlan = legacy ? List.of() : ofOrder.stream()
                    .filter(row -> !onManifest.contains(row.getId())).toList();
            if (ordersOnBoard.contains(orderId)) {
                // Goods of the order leave on this vehicle: the order lets them go now - on hold, cancelled, unpaid or
                // (no partial shipments) units outside the plan are refused here, at every vehicle - and records that
                // goods left: from now it is no longer cancelled nor its address changed (review of #162; LC-HUY /
                // LC-SAUXEP, decision 04/12/2026: the first vehicle carrying the order handed over).
                recordGoodsLeft(orderId, unitsInPlan.getOrDefault(orderId, List.of()), now, onManifest.stream()
                        .map(rows::get).filter(row -> row.getOrderId().equals(orderId)).findFirst().orElseThrow());
                // 17 BR-27 / E23: the customer hears of each vehicle with goods of the order, in the portal's inbox.
                if (order != null) {
                    timeline.vehicleLeft(new com.stockflow.contracts.VehicleHandedOver(Identifiers.newId(), load.id(),
                            load.code(), load.warehouseId(), orderId, order.orderNumber(), order.customerId(),
                            load.waybillNo(), load.vehiclePlate(), now,
                            load.assignment() == null ? null : load.driverName()));
                }
            }
            if (completing.isEmpty()) {
                continue;
            }
            completing.sort(Comparator.comparing(ShipmentJpaEntity::getReadyAt).thenComparing(ShipmentJpaEntity::getId));
            List<UUID> read = new ArrayList<>(completing.stream().map(ShipmentJpaEntity::getId).toList());
            restInPlan.forEach(row -> read.add(row.getId()));
            List<PackageJpaEntity> sealed = packages.findByShipmentIdIn(read).stream()
                    .filter(p -> p.getStatus().ships()).toList();
            Map<UUID, List<ShipmentHandover.Line>> linesByShipment = linesOf(sealed);
            Map<UUID, Long> parcelCount = sealed.stream().collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId,
                    Collectors.counting()));
            List<ShipmentHandover.Line> stillComing = new ArrayList<>();
            restInPlan.forEach(row -> stillComing.addAll(linesByShipment.getOrDefault(row.getId(), List.of())));
            for (int i = 0; i < completing.size(); i++) {
                ShipmentJpaEntity row = completing.get(i);
                List<ShipmentHandover.Line> leavingWith = new ArrayList<>(stillComing);
                completing.subList(i + 1, completing.size()).forEach(later -> leavingWith.addAll(
                        linesByShipment.getOrDefault(later.getId(), List.of())));
                // The vehicle it left on last: this one, or (legacy) the last of its vehicles to leave before.
                DispatchLoadJpaEntity lastLoad = !legacy || onManifest.contains(row.getId()) ? header
                        : vehiclesOfShipment.get(row.getId()).stream().map(live::get).filter(Objects::nonNull)
                        .max(Comparator.comparing(DispatchLoadJpaEntity::getDispatchedAt,
                                Comparator.nullsLast(Comparator.naturalOrder()))).orElse(header);
                handOver(row, lastLoad.getId(), lastLoad.getCode(),
                        linesByShipment.getOrDefault(row.getId(), List.of()), leavingWith,
                        parcelCount.getOrDefault(row.getId(), 0L).intValue(), by, now);
                handedOver++;
            }
        }
        header = store.save(load, header);
        docs.confirm(print.getId(), new LinkedHashSet<>(request.confirmedDocuments()), by, now);
        // Round 4 R4-1 / R4-3, round 5 R5-1: only once the whole plan has left - every rider on a vehicle of it handed
        // over with it - can goods riding with its batch have missed their ride; the plan's completion asks
        // (PlanVehicles.completeIfDispatched -> MissedRides), never one vehicle's departure.
        boolean planDone = planVehicles.completeIfDispatched(ctx.header(), plan, now, by);
        log.info("Load {} (vehicle {} of plan {}) dispatched: {} parcel(s), {} shipment(s) handed over, {} document(s) "
                        + "confirmed{}", load.code(), ctx.vehicle().seq(), plan.code(), parcelsByShipment.values().stream()
                        .mapToInt(Set::size).sum(), handedOver, request.confirmedDocuments().size(),
                planDone ? "; plan dispatched" : "");
        return detail(header, load);
    }

    /**
     * Legacy "LP-3" (plans confirmed before BR-56, 11/12/2026, with a shipment spread over several vehicles): of the
     * order's shipments waiting in the plan, those this vehicle's confirmation completes - every vehicle carrying them
     * has now left, and this one carries them. An order that may not ship in parts is one group (review of #162): its
     * shipments on vehicles that left before are handed over now with the ones on this vehicle. Kept for those plans
     * only, until their last vehicle leaves; a plan confirmed since hands each shipment over with its one vehicle.
     */
    private static List<ShipmentJpaEntity> completingAtLastVehicle(List<ShipmentJpaEntity> ofOrder, boolean inParts,
                                                                   Map<UUID, Set<UUID>> vehiclesOfShipment,
                                                                   java.util.function.Predicate<UUID> gone,
                                                                   UUID thisVehicle) {
        List<ShipmentJpaEntity> completing = new ArrayList<>();
        if (inParts) {
            ofOrder.stream().filter(row -> vehiclesOfShipment.get(row.getId()).stream().allMatch(gone))
                    .filter(row -> vehiclesOfShipment.get(row.getId()).contains(thisVehicle))
                    .forEach(completing::add);
        } else if (ofOrder.stream().allMatch(row -> vehiclesOfShipment.get(row.getId()).stream().allMatch(gone))
                && ofOrder.stream().anyMatch(row -> vehiclesOfShipment.get(row.getId()).contains(thisVehicle))) {
            completing.addAll(ofOrder);
        }
        return completing;
    }

    /**
     * Steps 3 of the handover: the print the dispatcher ticked is the load's latest and the load still says what it
     * says. Nothing printed is {@code LOAD_DOCUMENTS_NOT_PRINTED}; another print, a newer one made meanwhile, or a load
     * that changed since is {@code LOAD_DOCUMENTS_OUTDATED}, with when the latest was printed.
     */
    private DispatchLoadDocumentPrintJpaEntity requirePrintCurrent(HandoverDocuments docs,
                                                                   HandoverDocuments.Contents contents,
                                                                   Handover request) {
        DispatchLoad load = contents.load();
        DispatchLoadDocumentPrintJpaEntity latest = docs.latestPrint(load.id()).orElseThrow(() ->
                new BusinessException(ErrorCode.LOAD_DOCUMENTS_NOT_PRINTED, ("Load %s has no document pack printed: "
                        + "print it before the handover").formatted(load.code())));
        if (!latest.getId().equals(request.printId()) || !latest.getContentHash().equals(docs.hash(contents))) {
            throw new BusinessException(ErrorCode.LOAD_DOCUMENTS_OUTDATED, ("Load %s changed after its documents were "
                    + "printed at %s: print them again").formatted(load.code(), latest.getPrintedAt()), List.of(),
                    Map.of("printedAt", latest.getPrintedAt().toString()));
        }
        return latest;
    }

    /** Step 4: the documents ticked, as a set, are exactly the documents of that print. */
    private static void requireEveryDocumentTicked(HandoverDocuments docs, DispatchLoadDocumentPrintJpaEntity print,
                                                   java.util.Collection<String> confirmed) {
        Set<String> printed = docs.documentsOf(print.getId()).stream().map(HandoverDocuments.Doc::key)
                .collect(Collectors.toCollection(java.util.TreeSet::new));
        Set<String> ticked = confirmed == null ? Set.of() : new java.util.TreeSet<>(confirmed);
        if (!printed.equals(ticked)) {
            List<String> missing = printed.stream().filter(key -> !ticked.contains(key)).toList();
            List<String> unknown = ticked.stream().filter(key -> !printed.contains(key)).toList();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("missing", missing);
            if (!unknown.isEmpty()) {
                details.put("unknown", unknown);
            }
            throw new BusinessException(ErrorCode.LOAD_DOCUMENTS_NOT_CONFIRMED, ("%d document(s) of the printed pack "
                    + "are not ticked").formatted(missing.size()), List.of(), details);
        }
    }

    /**
     * The check the vehicle's "start loading" made and the handover makes now (review of #162): an order that may not
     * ship in parts leaves whole with the plan - refused before anything is written, so no vehicle is stuck half way
     * (BR-14 forbids reopening the plan once a vehicle left).
     */
    private void requirePlanCarriesTheRest(LoadPlan plan, List<UUID> onBoard) {
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(planShipments(plan, onBoard))
                .stream().collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, List<ShipmentHandover.Line>> inPlan = unitsInPlan(plan, rows);
        onBoard.stream().map(rows::get).filter(Objects::nonNull)
                .collect(Collectors.toMap(ShipmentJpaEntity::getOrderId, Function.identity(), (a, b) -> a,
                        java.util.TreeMap::new))
                .forEach((orderId, row) -> named(row, () -> orders.requirePlanCarriesTheRest(orderId,
                        inPlan.getOrDefault(orderId, List.of()))));
    }

    private HandoverDocuments handoverDocuments;

    /** Setter-injected, as {@link #ridingTogether}: the constructor is the one the unit tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void handoverDocuments(HandoverDocuments handoverDocuments) {
        this.handoverDocuments = handoverDocuments;
    }

    private HandoverDocuments handoverDocuments() {
        return Objects.requireNonNull(handoverDocuments, "the handover document pack is not wired");
    }

    /** Setter-injected, as the order module's ports elsewhere: the constructor is the one every test builds. */
    @org.springframework.beans.factory.annotation.Autowired
    void ridingTogether(RidingTogether ridingTogether) {
        this.ridingTogether = ridingTogether;
    }

    private RidingTogether ridingTogether;

    /** Round 2 N2 / round 3 R3-4: the rider rule, as the load planner checks it at confirmation. */
    private void requireRidersWithTheirBatch(List<UUID> onManifest, Map<UUID, ShipmentJpaEntity> rows,
                                             Map<UUID, Set<UUID>> vehiclesOfShipment) {
        if (ridingTogether != null && !onManifest.isEmpty()) {
            ridingTogether.requireRidersWithTheirBatch(vehiclesOfShipment);
        }
    }

    /**
     * Per order, the units of its parcels placed in the plan whose shipment still waits for dispatch (the partial check
     * of the order's gate). Orders whose parcels record no contents get none (not checked, as everywhere).
     */
    private Map<UUID, List<ShipmentHandover.Line>> unitsInPlan(LoadPlan plan, Map<UUID, ShipmentJpaEntity> rows) {
        Set<UUID> placed = plan.placedPackageIds();
        Map<UUID, UUID> shipmentOf = new HashMap<>();
        plan.members().stream().filter(m -> m.active() && placed.contains(m.packageId()))
                .forEach(m -> shipmentOf.put(m.packageId(), m.shipmentId()));
        Map<UUID, Map<UUID, Integer>> totals = new HashMap<>();
        if (!shipmentOf.isEmpty()) {
            for (ParcelContents.Line line : contents.of(shipmentOf.keySet())) {
                ShipmentJpaEntity row = rows.get(shipmentOf.get(line.packageId()));
                if (row != null && row.getStatus() == ShipmentStatus.READY_TO_DISPATCH) {
                    totals.computeIfAbsent(row.getOrderId(), k -> new LinkedHashMap<>())
                            .merge(line.orderLineId(), line.quantity(), Integer::sum);
                }
            }
        }
        Map<UUID, List<ShipmentHandover.Line>> out = new HashMap<>();
        totals.forEach((order, lines) -> out.put(order, lines.entrySet().stream()
                .map(e -> new ShipmentHandover.Line(e.getKey(), e.getValue())).toList()));
        return out;
    }

    /** The order's gate as goods leave (G3-Q4 balance, hold, cancellation, partial), naming a shipment of it on board. */
    private void recordGoodsLeft(UUID orderId, List<ShipmentHandover.Line> inPlan, Instant at,
                                 ShipmentJpaEntity onBoard) {
        named(onBoard, () -> orders.recordGoodsLeft(orderId, at, inPlan));
    }

    /** The order's refusal of {@code call}, naming a shipment of it with its code, message and fields kept. */
    private static void named(ShipmentJpaEntity onBoard, Runnable call) {
        try {
            call.run();
        } catch (BusinessException refused) {
            List<FieldError> fields = new ArrayList<>(refused.fieldErrors());
            fields.add(FieldError.of("shipmentCode", onBoard.getCode()));
            BusinessException named = new BusinessException(refused.errorCode(), "Shipment %s: %s".formatted(
                    onBoard.getCode(), refused.getMessage()), fields);
            named.initCause(refused);
            throw named;
        }
    }

    // ------------------------------------------------------------------ the printable manifest

    @Override
    @Transactional(readOnly = true)
    public Manifest manifest(UUID loadId) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        DispatchLoad load = store.load(header);
        // SCRUM-392: a plan's vehicle carries - and its manifest lists - only the parcels placed on it.
        PlanVehicles.PlanOfLoad ctx = header.getLoadPlanVehicleId() == null ? null : planVehicles.read(header);
        Set<UUID> placedHere = ctx == null ? null : ctx.placedHere();
        Map<UUID, DispatchLoad.Member> onManifest = load.members().stream().filter(DispatchLoad.Member::active)
                .collect(Collectors.toMap(DispatchLoad.Member::shipmentId, Function.identity(), (a, b) -> a,
                        LinkedHashMap::new));
        Set<UUID> onVehicle = load.activeParcels().stream().map(DispatchLoad.Loaded::packageId)
                .collect(Collectors.toSet());
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(onManifest.keySet()).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, List<PackageJpaEntity>> parcels = onManifest.isEmpty() ? Map.of()
                : packages.findByShipmentIdIn(onManifest.keySet()).stream()
                .filter(p -> p.getStatus().ships())
                .filter(p -> placedHere == null || placedHere.contains(p.getId()))
                .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode))
                .collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId));
        Map<UUID, ParcelContents.Carton> cartons = contents.cartons(parcels.values().stream()
                .flatMap(List::stream).map(PackageJpaEntity::getId).toList());
        List<ManifestShipment> lines = new ArrayList<>();
        BigDecimal weight = BigDecimal.ZERO;
        int parcelCount = 0;
        for (DispatchLoad.Member member : onManifest.values()) {
            ShipmentJpaEntity row = rows.get(member.shipmentId());
            OrderSummary order = orders.findById(row.getOrderId()).orElse(null);
            var address = order == null ? null : order.shippingAddress();
            List<PackageJpaEntity> own = parcels.getOrDefault(row.getId(), List.of());
            BigDecimal shipmentWeight = own.stream().map(PackageJpaEntity::getWeightKg).filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            weight = weight.add(shipmentWeight);
            parcelCount += own.size();
            lines.add(new ManifestShipment(row.getCode(), order == null ? null : order.orderNumber(),
                    address == null || address.recipientName() == null ? order == null ? null : order.contactName()
                            : address.recipientName(),
                    address == null || address.phone() == null ? order == null ? null : order.contactPhone()
                            : address.phone(),
                    address == null ? null : addressLine(address), own.size(), shipmentWeight,
                    own.stream().map(p -> {
                        ParcelContents.Carton carton = cartons.get(p.getId());
                        return new ManifestParcel(p.getLabelCode(),
                                p.getLabelVersion() > 0 ? ShippingLabelCode.format(p.getLabelCode(),
                                        p.getLabelVersion()) : null, p.getLpn(),
                                carton == null ? null : carton.sku(), carton == null ? 0 : carton.units(),
                                p.getWeightKg(), p.getLengthCm(), p.getWidthCm(), p.getHeightCm(),
                                onVehicle.contains(p.getId()));
                    }).toList(), order == null ? null : order.customerId()));
        }
        var warehouse = warehouses.findWarehouse(header.getWarehouseId());
        String dispatcher = header.getDispatchedBy() == null ? null
                : identities.displayNames(List.of(header.getDispatchedBy())).get(header.getDispatchedBy());
        return new Manifest(header.getCode(), header.getStatus().name(), warehouse.map(w -> w.name()).orElse(null),
                warehouse.map(w -> w.address()).orElse(null),
                header.getVehiclePlate(), header.getDriverName(), header.getDriverPhone(), header.getCarrierRepresentative(), header.getSignatureRef(),
                header.getHandoverNote(), header.getDispatchedAt(), dispatcher, lines, lines.size(), parcelCount,
                weight, clock.instant(), ctx == null ? null : ctx.plan().code(), ctx == null || ctx.vehicle() == null ? null : ctx.vehicle().seq(),
                ctx == null || ctx.vehicle() == null ? null : ctx.vehicle().spec().code(), header.getWaybillNo(),
                vehicleOf(ctx));
    }

    private static String addressLine(OrderSummary.AddressSummary a) {
        return java.util.stream.Stream.of(a.line1(), a.line2(), a.wardName(), a.provinceName())
                .filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
    }

    // ------------------------------------------------------------------ internals

    private DispatchLoadJpaEntity lockLoad(UUID loadId) {
        DispatchLoadJpaEntity header = loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        return header;
    }

    /** The code of the open or dispatched load each shipment is on, when it is not {@code loadId}. */
    private Map<UUID, String> otherLoads(Set<UUID> shipmentIds, UUID loadId) {
        List<DispatchLoadShipmentJpaEntity> on = members.findByShipmentIdInAndActiveTrue(shipmentIds).stream()
                .filter(m -> !m.getLoadId().equals(loadId)).toList();
        if (on.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> codes = loads.findByIdIn(on.stream().map(DispatchLoadShipmentJpaEntity::getLoadId)
                .collect(Collectors.toSet())).stream().collect(Collectors.toMap(DispatchLoadJpaEntity::getId,
                DispatchLoadJpaEntity::getCode));
        return on.stream().collect(Collectors.toMap(DispatchLoadShipmentJpaEntity::getShipmentId,
                m -> codes.getOrDefault(m.getLoadId(), "?"), (a, b) -> a));
    }

    private static DispatchLoad.ShipmentFacts facts(ShipmentJpaEntity row, String otherLoadCode) {
        return new DispatchLoad.ShipmentFacts(row.getId(), row.getCode(), row.getWarehouseId(), row.getStatus(),
                otherLoadCode);
    }

    private LoadDetail detail(DispatchLoadJpaEntity header, DispatchLoad load) {
        List<DispatchLoad.Member> active = load.members().stream().filter(DispatchLoad.Member::active).toList();
        Set<UUID> ids = active.stream().map(DispatchLoad.Member::shipmentId).collect(Collectors.toSet());
        Map<UUID, ShipmentJpaEntity> rows = ids.isEmpty() ? Map.of() : shipments.findByIdIn(ids).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        // SCRUM-392: a plan's vehicle shows only the parcels placed on it.
        PlanVehicles.PlanOfLoad ctx = header.getLoadPlanVehicleId() == null ? null : planVehicles.read(header);
        Set<UUID> placedHere = ctx == null ? null : ctx.placedHere();
        Map<UUID, List<PackageJpaEntity>> parcels = ids.isEmpty() ? Map.of() : packages.findByShipmentIdIn(ids)
                .stream().filter(p -> p.getStatus().ships())
                .filter(p -> placedHere == null || placedHere.contains(p.getId()))
                .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode))
                .collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId));
        Map<UUID, DispatchLoad.Loaded> onVehicle = load.activeParcels().stream()
                .collect(Collectors.toMap(DispatchLoad.Loaded::packageId, Function.identity()));
        Map<UUID, String> orderNumbers = ids.isEmpty() ? new HashMap<>() : picks.findByOrderIdIn(rows.values().stream()
                .map(ShipmentJpaEntity::getOrderId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(PickJpaEntity::getOrderId, PickJpaEntity::getOrderNumber, (a, b) -> a));
        List<LoadShipment> lines = new ArrayList<>();
        Map<UUID, UUID> tasks = context.tasks(rows.values());
        Map<UUID, List<UUID>> together = ridingTogether == null || rows.isEmpty() ? Map.of()
                : ridingTogether.partnersOf(rows.values());
        // Every person the load names - who started loading, booked, dispatched, scanned each parcel on - in one call.
        Set<UUID> people = new HashSet<>();
        Stream.of(header.getDispatchedBy(), header.getLoadingStartedBy(), header.getBookedBy(), header.getAssignedBy(),
                        header.getCompletedBy())
                .filter(Objects::nonNull).forEach(people::add);
        onVehicle.values().stream().map(DispatchLoad.Loaded::loadedBy).filter(Objects::nonNull).forEach(people::add);
        Map<UUID, String> names = people.isEmpty() ? new HashMap<>() : new HashMap<>(identities.displayNames(people));
        int expected = 0;
        for (DispatchLoad.Member member : active) {
            ShipmentJpaEntity row = rows.get(member.shipmentId());
            List<LoadParcel> own = parcels.getOrDefault(member.shipmentId(), List.of()).stream().map(p -> {
                DispatchLoad.Loaded l = onVehicle.get(p.getId());
                String barcode = p.getLabelVersion() > 0
                        ? ShippingLabelCode.format(p.getLabelCode(), p.getLabelVersion()) : null;
                boolean rescan = l != null && p.getLabelVersion() > 0
                        && !Objects.equals(l.scannedLabelVersion(), p.getLabelVersion());
                return new LoadParcel(p.getId(), p.getLabelCode(), p.getLpn(), p.getWeightKg(), l != null,
                        l == null ? null : l.loadedAt(), l == null ? null : l.loadedBy(),
                        l == null || l.loadedBy() == null ? null : names.get(l.loadedBy()), barcode, rescan,
                        p.isLegacyLabel());
            }).toList();
            expected += own.size();
            lines.add(new LoadShipment(row.getId(), row.getCode(), row.getOrderId(),
                    orderNumbers.get(row.getOrderId()), tasks.get(row.getId()), row.getStatus().name(), own.size(),
                    (int) own.stream().filter(LoadParcel::loaded).count(), own,
                    together.getOrDefault(row.getId(), List.of())));
        }
        DispatchLoadJpaEntity replacement = replacementOf(header, ctx);
        PackView pack = packOf(header, load, ctx);
        var warehouse = warehouses.findWarehouse(header.getWarehouseId()).orElse(null);
        String warehouseName = warehouse == null ? null : warehouse.name();
        return new LoadDetail(header.getId(), header.getCode(), header.getWarehouseId(), warehouseName,
                header.getStatus().name(), header.getVehiclePlate(), header.getDriverName(),
                header.getDriverPhone(), header.getLoadingStartedAt(), header.getLoadingStartedBy(),
                header.getDispatchedAt(), header.getDispatchedBy(), names.get(header.getDispatchedBy()),
                header.getCarrierRepresentative(), header.getSignatureRef(), header.getHandoverNote(),
                header.getCancelledAt(), header.getCancelReason(), lines.size(), expected, onVehicle.size(),
                header.getVersion(), lines, ctx == null ? null : ctx.header().getId(), ctx == null ? null : ctx.plan().code(),
                ctx == null || ctx.vehicle() == null ? null : ctx.vehicle().seq(),
                ctx == null || ctx.vehicle() == null ? null : ctx.vehicle().spec().code(), header.getBookedAt(),
                header.getBookedBy(), header.getBookingCancelledAt(), header.getBookingCancelReason(),
                pendingUnloads(load), load.status() == LoadStatus.CANCELLED && header.getBookedAt() != null,
                header.getCancelReasonCode() == null ? null : header.getCancelReasonCode().name(),
                replacement == null ? null : replacement.getId(), replacement == null ? null : replacement.getCode(),
                header.getWaybillNo(), List.of(), names.get(header.getLoadingStartedBy()),
                names.get(header.getBookedBy()), warehouse == null ? null : warehouse.prefix(), bookedPrice(load),
                trackingMilestones(header.getId(), rows), pack.documentPack(), pack.missing(), header.getBookingNote(),
                vehicleOf(ctx), assignmentOf(header, names), header.getCompletedAt() == null ? null
                        : new CompletionView(header.getCompletedAt(), header.getCompletedBy(),
                        names.get(header.getCompletedBy()), header.isCompletedOnBehalf()));
    }

    /** NC-1b: the plan vehicle's type name and cargo box (inner length × width × height, mm) and payload, as the plan has them. */
    private VehicleView vehicleOf(PlanVehicles.PlanOfLoad ctx) {
        if (ctx == null || ctx.vehicle() == null) {
            return null;
        }
        var spec = ctx.vehicle().spec();
        String name = vehicleTypes.findById(spec.typeId())
                .map(com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity::getName).orElse(spec.code());
        return new VehicleView(spec.typeId(), spec.code(), name, spec.kind().name(), spec.innerLengthMm(),
                spec.innerWidthMm(), spec.innerHeightMm(), spec.maxPayloadKg());
    }

    /** The handover document pack of the vehicle as the screen shows it: the latest print and what is still missing. */
    private record PackView(Dispatching.DocumentPack documentPack, List<String> missing) {
        static final PackView NONE = new PackView(null, List.of());
    }

    /**
     * 09 BR-37: what an assigned vehicle is missing before its documents can be printed ({@code DRIVER_NOT_ELIGIBLE}: the
     * assigned driver would fail the handover's check now; {@code REPRINT}: a carton with a label to print again; a
     * LOADING trip of before also {@code DRIVER}, {@code PLATE}, {@code WAYBILL}), and its
     * latest print - {@code current}
     * only while the load still says what the paper says. A vehicle that left has its last print as it was; a load that
     * is not a vehicle of a plan, planned or cancelled has none.
     */
    private PackView packOf(DispatchLoadJpaEntity header, DispatchLoad load, PlanVehicles.PlanOfLoad ctx) {
        LoadStatus status = load.status();
        // Unwired only in a unit test that builds the service by hand: Spring injects it (a required setter).
        if (handoverDocuments == null || ctx == null || status == LoadStatus.PLANNED
                || status == LoadStatus.CANCELLED) {
            return PackView.NONE;
        }
        HandoverDocuments docs = handoverDocuments();
        java.util.function.Supplier<HandoverDocuments.Contents> contents = new java.util.function.Supplier<>() {
            private HandoverDocuments.Contents read;

            @Override
            public HandoverDocuments.Contents get() {
                if (read == null) {
                    read = docs.contents(header, load, ctx);
                }
                return read;
            }
        };
        Dispatching.DocumentPack pack = docs.pack(header.getId(), status, contents)
                .map(p -> new Dispatching.DocumentPack(p.printId(), p.printedAt(), p.printedBy(), p.printedByName(),
                        p.current(), p.documents().stream().map(d -> new Dispatching.PackDocument(d.key(), d.kind(),
                                d.refCode())).toList()))
                .orElse(null);
        List<String> missing = new ArrayList<>();
        if (status == LoadStatus.ASSIGNED) {
            // Contract P2: the handover would refuse this driver now (stopped, no longer of the warehouse, account
            // closed) - the screen asks for another before printing. Only the detail reads it: no call per list row.
            if (loadAssignments != null && !loadAssignments.driverStillEligible(header)) {
                missing.add("DRIVER_NOT_ELIGIBLE");
            }
            if (!docs.labelsToReprint(contents.get()).isEmpty()) {
                missing.add("REPRINT");
            }
        } else if (status == LoadStatus.VEHICLE_BOOKED || status == LoadStatus.LOADING) {
            if (header.getDriverName() == null) {
                missing.add("DRIVER");
            }
            if (header.getVehiclePlate() == null) {
                missing.add("PLATE");
            }
            if (header.getWaybillNo() == null) {
                missing.add("WAYBILL");
            }
            if (!docs.labelsToReprint(contents.get()).isEmpty()) {
                missing.add("REPRINT");
            }
        }
        return new PackView(pack, missing);
    }

    private static BookedPriceView bookedPrice(DispatchLoad load) {
        DispatchLoad.BookedPrice p = load.bookedPrice();
        return p == null ? null : new BookedPriceView(p.price(), p.at());
    }

    /**
     * 09 §4.5, BR-51: the trip's journey in the order recorded, with who tapped or typed each milestone and, for
     * ARRIVED, the shipment's code ({@code onManifest} holds those on the trip; another, taken off since, is read).
     */
    private List<TrackingMilestoneView> trackingMilestones(UUID loadId, Map<UUID, ShipmentJpaEntity> onManifest) {
        var rows = milestones.findByLoadIdOrderByRecordedAtAscIdAsc(loadId);
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<UUID> people = rows.stream().map(r -> r.getRecordedBy()).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        Set<UUID> elsewhere = rows.stream().map(r -> r.getShipmentId())
                .filter(id -> id != null && !onManifest.containsKey(id)).collect(Collectors.toSet());
        Map<UUID, String> codes = new HashMap<>();
        onManifest.values().forEach(s -> codes.put(s.getId(), s.getCode()));
        if (!elsewhere.isEmpty()) {
            shipments.findByIdIn(elsewhere).forEach(s -> codes.put(s.getId(), s.getCode()));
        }
        return rows.stream().map(r -> new TrackingMilestoneView(r.getMilestone(), r.getCarrierReportedAt(),
                r.getRecordedAt(), r.getRecordedBy(), r.getRecordedBy() == null ? null : names.get(r.getRecordedBy()),
                r.getShipmentId(), r.getShipmentId() == null ? null : codes.get(r.getShipmentId()),
                r.isEnteredOnBehalf(), r.getNote())).toList();
    }

    /**
     * The live load that took the place of a vehicle called off under control (SCRUM-474), null when there is none: the
     * load is not such a cancelled vehicle, or nothing replaced it (nothing left to carry).
     */
    private DispatchLoadJpaEntity replacementOf(DispatchLoadJpaEntity header, PlanVehicles.PlanOfLoad ctx) {
        if (header.getStatus() != LoadStatus.CANCELLED || header.getCancelReasonCode() == null || ctx == null
                || ctx.vehicle() == null) {
            return null;
        }
        return planVehicles.liveLoads(ctx.plan()).get(ctx.vehicle().id());
    }

    /** The parcels still to take off (SCRUM-392, SCRUM-474). */
    private List<PendingUnload> pendingUnloads(DispatchLoad load) {
        List<DispatchLoad.Unload> pending = load.pendingUnloads();
        if (pending.isEmpty()) {
            return List.of();
        }
        Map<UUID, String> labels = packages.findAllById(pending.stream().map(DispatchLoad.Unload::packageId).toList())
                .stream().collect(Collectors.toMap(PackageJpaEntity::getId, PackageJpaEntity::getLabelCode));
        Map<UUID, String> codes = shipments.findByIdIn(pending.stream()
                .map(DispatchLoad.Unload::shipmentId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, ShipmentJpaEntity::getCode));
        return pending.stream().map(u -> new PendingUnload(u.packageId(), labels.get(u.packageId()),
                u.shipmentId(), codes.get(u.shipmentId()), u.reason(), u.requestedAt(),
                u.reasonCode() == null ? null : u.reasonCode().name())).toList();
    }

    /** SCRUM-392: the load is a vehicle of a plan whose code contains the term - one subquery, no row per plan. */
    private static Specification<DispatchLoadJpaEntity> inPlanCode(String term) {
        return (root, query, cb) -> {
            var sub = query.subquery(UUID.class);
            var vehicle = sub.from(LoadPlanVehicleJpaEntity.class);
            var plan = sub.from(LoadPlanJpaEntity.class);
            sub.select(vehicle.get("id")).where(cb.equal(vehicle.get("loadPlanId"), plan.get("id")),
                    Specs.<LoadPlanJpaEntity>contains("code", term).toPredicate(plan, query, cb));
            return root.get("loadPlanVehicleId").in(sub);
        };
    }

    /**
     * The load has, on its manifest now (an active member whose shipment is not cancelled), a shipment whose code - or,
     * with {@code byOrderNumber}, whose order's number - contains the term. One correlated subquery, no row per
     * shipment. The order number is the one the order's pick carries (as on the manifest), so no other module's schema is
     * touched.
     */
    private static Specification<DispatchLoadJpaEntity> onManifestShipment(String term, boolean byOrderNumber) {
        return (root, query, cb) -> {
            var sub = query.subquery(UUID.class);
            var member = sub.from(DispatchLoadShipmentJpaEntity.class);
            var shipment = sub.from(ShipmentJpaEntity.class);
            var on = new ArrayList<jakarta.persistence.criteria.Predicate>();
            on.add(cb.equal(member.get("loadId"), root.get("id")));
            on.add(cb.isTrue(member.get("active")));
            on.add(cb.equal(shipment.get("id"), member.get("shipmentId")));
            on.add(cb.notEqual(shipment.get("status"), ShipmentStatus.CANCELLED));
            if (byOrderNumber) {
                var pick = sub.from(PickJpaEntity.class);
                on.add(cb.equal(pick.get("orderId"), shipment.get("orderId")));
                on.add(Specs.<PickJpaEntity>contains("orderNumber", term).toPredicate(pick, query, cb));
            } else {
                on.add(Specs.<ShipmentJpaEntity>contains("code", term).toPredicate(shipment, query, cb));
            }
            sub.select(member.get("id")).where(on.toArray(jakarta.persistence.criteria.Predicate[]::new));
            return cb.exists(sub);
        };
    }

    private static LoadStatus loadStatus(String raw) {
        try {
            return LoadStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "Unknown load status",
                    List.of(FieldError.of("status", "must be one of " + java.util.Arrays.toString(
                            LoadStatus.values()))));
        }
    }
}
