package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.Journey;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.product.api.ProductService;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * <b>"Chuyến của tôi"</b>: the trips of the driver signed in, on the app (kltn-docs 09 §2 actor "Tài xế", §4.5, BR-51,
 * BR-55; XR-3, XR-4; owner decision q1 of P4). Always the caller's own trips - {@code dispatch_load.driver_user_id} is the
 * caller - in ASSIGNED, DISPATCHED or COMPLETED: any other trip, another driver's or none, is {@code LOAD_NOT_FOUND}
 * (nothing says it exists). What a driver reads is what the delivery needs - the stops, the receivers, the cartons by
 * SKU - and never a price, stock or another order (09 §2).
 *
 * <p>A stop is a shipment on the trip's manifest: the order's number, the customer, the delivery address and the
 * receiver from the order (through {@code order :: api}, all the trip's orders in one read), the cartons the plan placed
 * on this vehicle counted per SKU with the product's name ({@code product :: api}, one read). The milestones are tapped
 * through {@link TripJourneys}, the same path as the warehouse manager's on the driver's behalf.</p>
 */
@Service
@Transactional(readOnly = true)
public class DriverTrips {

    /** The statuses a driver sees their trip in (09 §5.2): assigned to them, out, back. */
    static final Set<LoadStatus> VISIBLE = Set.of(LoadStatus.ASSIGNED, LoadStatus.DISPATCHED, LoadStatus.COMPLETED);

    /** The milestones a driver taps (a trip of before, with those typed by a manager, is never a driver's). */
    private static final Set<String> TAPPED = Set.of(Journey.Milestone.DEPARTED.name(),
            Journey.Milestone.ARRIVED.name(), Journey.Milestone.RETURNED.name());

    /** {@code scope=done}: the trips back at the warehouse in the last 30 days. */
    static final Duration DONE_WINDOW = Duration.ofDays(30);

    /**
     * A trip in the list.
     *
     * @param stopCount    the shipments on the trip
     * @param packageCount the cartons on the vehicle: placed by the plan, or handed over once it left
     */
    public record DriverTripRow(UUID loadId, String code, String status, String vehiclePlate, String vehicleTypeName,
                                String warehouseName, int stopCount, int packageCount, Instant departedAt,
                                Instant completedAt, Instant assignedAt) { }

    /**
     * One trip, with its stops and journey.
     *
     * @param canDepart            "Rời kho" may be tapped now; {@code canReturn} "Về kho"
     * @param pendingShipmentCodes the shipments still waiting for their outcome: what keeps "Về kho" back (BR-55)
     */
    public record DriverTripDetail(UUID loadId, String code, String status, long version, String vehiclePlate,
                                   String vehicleTypeName, String warehouseName, String warehouseAddress,
                                   Instant dispatchedAt, Instant departedAt, Instant returnedAt, Instant completedAt,
                                   boolean canDepart, boolean canReturn, List<String> pendingShipmentCodes,
                                   List<Stop> stops, List<Milestone> milestones) { }

    /**
     * A delivery point: one shipment on the trip.
     *
     * @param status          the shipment's status (HANDED_OVER while with the driver, then its outcome)
     * @param canArrive       "Đã tới nơi" may be tapped now
     * @param cartonCount     the cartons of this shipment on this vehicle
     * @param result          its delivery record's result (DELIVERED, DELIVERED_WITH_EXCEPTIONS, FAILED); null before
     * @param deliveredOn     the Vietnam day it was delivered; null unless delivered
     * @param receivedCartons the cartons received, refused, missing ({@code refusedCartons}, {@code missingCartons}) -
     *                        of a delivery with exceptions or refused whole; null otherwise
     * @param canRecord       "Ghi kết quả" may be tapped now: out, DEPARTED, ARRIVED, still HANDED_OVER (P5)
     */
    public record Stop(UUID shipmentId, String shipmentCode, String orderNumber, String customerName,
                       String deliveryAddress, String receiverName, String receiverPhone, String status,
                       Instant arrivedAt, boolean canArrive, List<Line> lines, int cartonCount,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String result,
                       @JsonInclude(JsonInclude.Include.NON_NULL) java.time.LocalDate deliveredOn,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer receivedCartons,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer refusedCartons,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer missingCartons,
                       boolean canRecord) { }

    /** The cartons of one SKU in a stop. */
    public record Line(String sku, String productName, int cartons) { }

    /** A milestone of the journey: who tapped it, when, and whether the warehouse manager did it for the driver. */
    public record Milestone(String milestone, @JsonInclude(JsonInclude.Include.NON_NULL) UUID shipmentId,
                            Instant recordedAt, String recordedByName, boolean enteredOnBehalf) { }

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadShipmentJpaRepository members;
    private final DispatchLoadStore store;
    private final ShipmentJpaRepository shipments;
    private final PackageJpaRepository packages;
    private final ParcelContents contents;
    private final TrackingMilestoneJpaRepository milestones;
    private final VehicleJpaRepository vehicles;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final PlanVehicles planVehicles;
    private final TripJourneys journeys;
    private final OrderService orders;
    private final CustomerService customers;
    private final ProductService products;
    private final WarehouseService warehouses;
    private final IdentityService identities;
    private final DeliveryRecords deliveries;
    private final org.springframework.transaction.support.TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    DriverTrips(DispatchLoadJpaRepository loads, DispatchLoadShipmentJpaRepository members, DispatchLoadStore store,
                ShipmentJpaRepository shipments, PackageJpaRepository packages, ParcelContents contents,
                TrackingMilestoneJpaRepository milestones, VehicleJpaRepository vehicles,
                VehicleTypeJpaRepository vehicleTypes, PlanVehicles planVehicles, TripJourneys journeys,
                OrderService orders, CustomerService customers, ProductService products, WarehouseService warehouses,
                IdentityService identities, DeliveryRecords deliveries,
                org.springframework.transaction.support.TransactionOperations tx, Clock clock) {
        this.loads = loads;
        this.members = members;
        this.store = store;
        this.shipments = shipments;
        this.packages = packages;
        this.contents = contents;
        this.milestones = milestones;
        this.vehicles = vehicles;
        this.vehicleTypes = vehicleTypes;
        this.planVehicles = planVehicles;
        this.journeys = journeys;
        this.orders = orders;
        this.customers = customers;
        this.products = products;
        this.warehouses = warehouses;
        this.identities = identities;
        this.deliveries = deliveries;
        this.tx = tx;
        this.clock = clock;
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    /**
     * The caller's trips: {@code current} (the default) those ASSIGNED or DISPATCHED - at most one of each, BR-49 -
     * assigned last first; {@code done} those COMPLETED in the last 30 days, back last first.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for another scope
     */
    public List<DriverTripRow> list(String scope, CurrentUser driver) {
        String which = scope == null || scope.isBlank() ? "current" : scope.strip().toLowerCase(Locale.ROOT);
        List<DispatchLoadJpaEntity> found = switch (which) {
            case "current" -> loads.findByDriverUserIdAndStatusIn(driver.userId(),
                            List.of(LoadStatus.ASSIGNED, LoadStatus.DISPATCHED)).stream()
                    .sorted(Comparator.comparing(DispatchLoadJpaEntity::getAssignedAt,
                                    Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                            .thenComparing(DispatchLoadJpaEntity::getId)).toList();
            case "done" -> loads.findByDriverUserIdAndStatusAndCompletedAtGreaterThanEqualOrderByCompletedAtDescIdDesc(
                    driver.userId(), LoadStatus.COMPLETED, clock.instant().minus(DONE_WINDOW));
            default -> throw new BusinessException(ErrorCode.VALIDATION_FAILED, "scope is current or done",
                    List.of(FieldError.of("scope", "must be current or done")));
        };
        if (found.isEmpty()) {
            return List.of();
        }
        Set<UUID> ids = found.stream().map(DispatchLoadJpaEntity::getId).collect(Collectors.toSet());
        Map<UUID, Long> stopsOf = members.findByLoadIdInAndActiveTrue(ids).stream()
                .collect(Collectors.groupingBy(
                        com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity::getLoadId, Collectors.counting()));
        Map<UUID, Integer> placedOf = members.countParcelsOnLoads(ids).stream()
                .collect(Collectors.toMap(DispatchLoadShipmentJpaRepository.LoadParcelCount::getLoadId,
                        c -> (int) c.getParcels()));
        Map<UUID, Instant> departedOf = milestones.findByLoadIdInOrderByRecordedAtAscIdAsc(ids).stream()
                .filter(m -> Journey.Milestone.DEPARTED.name().equals(m.getMilestone()))
                .collect(Collectors.toMap(TrackingMilestoneJpaEntity::getLoadId, TrackingMilestoneJpaEntity::getRecordedAt,
                        (a, b) -> a));
        Map<UUID, WarehouseView> warehouseById = warehouses.findWarehouses(found.stream()
                .map(DispatchLoadJpaEntity::getWarehouseId).collect(Collectors.toSet()));
        Map<UUID, String> typeNames = vehicleTypeNames(found);
        return found.stream().map(l -> new DriverTripRow(l.getId(), l.getCode(), l.getStatus().name(),
                l.getVehiclePlate(), typeNames.get(l.getVehicleId()),
                nameOf(warehouseById.get(l.getWarehouseId())),
                stopsOf.getOrDefault(l.getId(), 0L).intValue(),
                l.getStatus().hasLeft() ? l.getPackageCount() : placedOf.getOrDefault(l.getId(), 0),
                departedOf.get(l.getId()), l.getCompletedAt(), l.getAssignedAt())).toList();
    }

    /**
     * One of the caller's trips with its stops and journey.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND} for a trip that is not the caller's, not ASSIGNED, DISPATCHED
     *         or COMPLETED, or none
     */
    public DriverTripDetail detail(UUID loadId, CurrentUser driver) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .filter(l -> driver.userId() != null && driver.userId().equals(l.getDriverUserId())
                        && VISIBLE.contains(l.getStatus()))
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        return detail(header, store.load(header));
    }

    // ---- the milestones (09 §4.5, BR-51, BR-55) --------------------------------------------------------------------

    /**
     * "Rời kho": the trip's DEPARTED milestone.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code TRACKING_MILESTONE_ALREADY_RECORDED};
     *         {@code OPTIMISTIC_LOCK}; {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}
     */
    @Transactional
    public DriverTripDetail departed(UUID loadId, Long version, CurrentUser driver) {
        return tap(loadId, Journey.Milestone.DEPARTED, null, version, driver);
    }

    /**
     * "Đã tới nơi": the ARRIVED milestone of one shipment on the trip.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code SHIPMENT_NOT_ON_TRIP};
     *         {@code TRACKING_MILESTONE_ALREADY_RECORDED}; {@code OPTIMISTIC_LOCK};
     *         {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRIP_NOT_DEPARTED}; {@code SHIPMENT_ALREADY_SETTLED}
     */
    @Transactional
    public DriverTripDetail arrived(UUID loadId, UUID shipmentId, Long version, CurrentUser driver) {
        return tap(loadId, Journey.Milestone.ARRIVED, shipmentId, version, driver);
    }

    /**
     * "Về kho": the RETURNED milestone, and the trip COMPLETED; its vehicle and its driver are free again.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code TRACKING_MILESTONE_ALREADY_RECORDED};
     *         {@code OPTIMISTIC_LOCK}; {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRIP_NOT_DEPARTED};
     *         {@code TRIP_SHIPMENTS_PENDING} ({@code details.shipmentCodes})
     */
    @Transactional
    public DriverTripDetail returned(UUID loadId, Long version, CurrentUser driver) {
        return tap(loadId, Journey.Milestone.RETURNED, null, version, driver);
    }

    // ---- the delivery (09 §4.3, BR-50, BR-53; P5) --------------------------------------------------------------------

    /**
     * "Ghi kết quả": the driver records one shipment's delivery, once ({@link DeliveryRecords#record}); answers with the
     * trip as it then is.
     *
     * @throws BusinessException as {@link DeliveryRecords#record}
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public DriverTripDetail recordDelivery(UUID loadId, UUID shipmentId, DeliveryRecords.Recording recording,
                                           CurrentUser driver) {
        DeliveryRecords.Recorded recorded = deliveries.record(loadId, shipmentId, recording,
                DeliveryRecords.Recorder.DRIVER, driver);
        return tx.execute(status -> detail(recorded.header(), recorded.load()));
    }

    /**
     * A transport incident on the road (BR-53), on the driver's trip; answers with the trip as it then is.
     *
     * @throws BusinessException as {@link DeliveryRecords#recordIncident}
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public DriverTripDetail recordIncident(UUID loadId, com.stockflow.fulfillment.internal.domain.DeliveryRecording
            .Incident incident, UUID shipmentId, Long version, CurrentUser driver) {
        DeliveryRecords.Recorded recorded = deliveries.recordIncident(loadId, incident, shipmentId, version,
                DeliveryRecords.Recorder.DRIVER, driver);
        return tx.execute(status -> detail(recorded.header(), recorded.load()));
    }

    private DriverTripDetail tap(UUID loadId, Journey.Milestone milestone, UUID shipmentId, Long version,
                                 CurrentUser driver) {
        TripJourneys.Tapped tapped = journeys.tap(loadId, milestone, shipmentId, version, null,
                TripJourneys.Tapper.DRIVER, driver);
        return detail(tapped.header(), tapped.load());
    }

    // ---- the detail ------------------------------------------------------------------------------------------------

    private DriverTripDetail detail(DispatchLoadJpaEntity header, DispatchLoad load) {
        Journey journey = journeys.journeyOf(load);
        List<UUID> onTrip = load.activeShipments();
        Map<UUID, ShipmentJpaEntity> rows = onTrip.isEmpty() ? Map.of() : shipments.findByIdIn(onTrip).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Map<UUID, OrderSummary> orderById = orders.findAllById(rows.values().stream().map(ShipmentJpaEntity::getOrderId)
                .collect(Collectors.toSet()));
        Map<UUID, String> customerNames = customers.fullNames(orderById.values().stream()
                .map(OrderSummary::customerId).filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<UUID, List<PackageJpaEntity>> parcels = parcelsOnThisVehicle(header, onTrip);
        Map<UUID, ParcelContents.Carton> cartons = contents.cartons(parcels.values().stream().flatMap(List::stream)
                .map(PackageJpaEntity::getId).toList());
        Set<String> skus = cartons.values().stream().map(ParcelContents.Carton::sku).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, String> productNames = skus.isEmpty() ? Map.of() : products.variantNamesOf(skus);

        List<TrackingMilestoneJpaEntity> journal = milestones.findByLoadIdOrderByRecordedAtAscIdAsc(header.getId())
                .stream().filter(m -> TAPPED.contains(m.getMilestone())).toList();
        Map<UUID, Instant> arrivedAt = onTrip.isEmpty() ? Map.of()
                : milestones.findByShipmentIdInAndMilestone(onTrip, Journey.Milestone.ARRIVED.name()).stream()
                .collect(Collectors.toMap(TrackingMilestoneJpaEntity::getShipmentId,
                        TrackingMilestoneJpaEntity::getRecordedAt, (a, b) -> a));
        Set<UUID> people = new HashSet<>();
        journal.stream().map(TrackingMilestoneJpaEntity::getRecordedBy).filter(Objects::nonNull).forEach(people::add);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);

        Map<UUID, DeliveryRecords.StopRecord> recordsOf = deliveries.stopRecords(onTrip);
        List<Stop> stops = new ArrayList<>();
        for (UUID shipmentId : onTrip) {
            ShipmentJpaEntity row = rows.get(shipmentId);
            if (row == null) {
                continue;
            }
            OrderSummary order = orderById.get(row.getOrderId());
            DeliveryRecords.StopRecord record = recordsOf.get(shipmentId);
            boolean byCarton = record != null && record.receivedCartons() + record.refusedCartons()
                    + record.missingCartons() > 0;
            OrderSummary.AddressSummary address = order == null ? null : order.shippingAddress();
            Map<String, Integer> bySku = new TreeMap<>();
            List<PackageJpaEntity> own = parcels.getOrDefault(shipmentId, List.of());
            own.forEach(p -> {
                ParcelContents.Carton carton = cartons.get(p.getId());
                bySku.merge(carton == null || carton.sku() == null ? "" : carton.sku(), 1, Integer::sum);
            });
            stops.add(new Stop(shipmentId, row.getCode(), order == null ? null : order.orderNumber(),
                    order == null ? null : customerNames.get(order.customerId()),
                    address == null ? null : addressLine(address),
                    address == null || address.recipientName() == null
                            ? order == null ? null : order.contactName() : address.recipientName(),
                    address == null || address.phone() == null
                            ? order == null ? null : order.contactPhone() : address.phone(),
                    row.getStatus().name(), arrivedAt.get(shipmentId), journey.canArrive(shipmentId),
                    bySku.entrySet().stream().map(e -> new Line(e.getKey().isEmpty() ? null : e.getKey(),
                            e.getKey().isEmpty() ? null : productNames.get(e.getKey()), e.getValue())).toList(),
                    own.size(), record == null ? null : record.result(), record == null ? null : record.deliveredOn(),
                    byCarton ? record.receivedCartons() : null, byCarton ? record.refusedCartons() : null,
                    byCarton ? record.missingCartons() : null,
                    record == null && header.getStatus() == LoadStatus.DISPATCHED && journey.departed()
                            && row.getStatus() == com.stockflow.fulfillment.internal.domain.ShipmentStatus.HANDED_OVER
                            && arrivedAt.containsKey(shipmentId)));
        }
        WarehouseView warehouse = warehouses.findWarehouse(header.getWarehouseId()).orElse(null);
        return new DriverTripDetail(header.getId(), header.getCode(), header.getStatus().name(), header.getVersion(),
                header.getVehiclePlate(), vehicleTypeNames(List.of(header)).get(header.getVehicleId()),
                warehouse == null ? null : warehouse.name(), warehouse == null ? null : warehouse.address(),
                header.getDispatchedAt(), timeOf(journal, Journey.Milestone.DEPARTED),
                timeOf(journal, Journey.Milestone.RETURNED), header.getCompletedAt(), journey.canDepart(),
                journey.canReturn(), journey.pendingShipmentCodes(), stops,
                journal.stream().map(m -> new Milestone(m.getMilestone(), m.getShipmentId(), m.getRecordedAt(),
                        names.get(m.getRecordedBy()), m.isEnteredOnBehalf())).toList());
    }

    /**
     * The cartons of each shipment on this vehicle: those its plan placed here (a shipment may span vehicles, LP-3);
     * every shipping carton of the shipment on a trip with no plan.
     */
    private Map<UUID, List<PackageJpaEntity>> parcelsOnThisVehicle(DispatchLoadJpaEntity header, List<UUID> onTrip) {
        if (onTrip.isEmpty()) {
            return Map.of();
        }
        Set<UUID> placedHere = header.getLoadPlanVehicleId() == null ? null
                : planVehicles.read(header).placedHere();
        return packages.findByShipmentIdIn(onTrip).stream().filter(p -> p.getStatus().ships())
                .filter(p -> placedHere == null || placedHere.contains(p.getId()))
                .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode,
                        Comparator.nullsLast(Comparator.<String>naturalOrder())))
                .collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId, LinkedHashMap::new,
                        Collectors.toList()));
    }

    /** The type name of each trip's vehicle, by vehicle id, in two reads. */
    private Map<UUID, String> vehicleTypeNames(Collection<DispatchLoadJpaEntity> trips) {
        Set<UUID> vehicleIds = trips.stream().map(DispatchLoadJpaEntity::getVehicleId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (vehicleIds.isEmpty()) {
            return Map.of();
        }
        List<VehicleJpaEntity> found = vehicles.findAllById(vehicleIds);
        Map<UUID, String> typeName = vehicleTypes.findAllById(found.stream().map(VehicleJpaEntity::getVehicleTypeId)
                        .collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(VehicleTypeJpaEntity::getId, VehicleTypeJpaEntity::getName));
        Map<UUID, String> out = new LinkedHashMap<>();
        found.forEach(v -> out.put(v.getId(), typeName.get(v.getVehicleTypeId())));
        return out;
    }

    private static Instant timeOf(List<TrackingMilestoneJpaEntity> journal, Journey.Milestone milestone) {
        return journal.stream().filter(m -> milestone.name().equals(m.getMilestone()))
                .map(TrackingMilestoneJpaEntity::getRecordedAt).findFirst().orElse(null);
    }

    private static String addressLine(OrderSummary.AddressSummary a) {
        return Stream.of(a.line1(), a.line2(), a.wardName(), a.provinceName())
                .filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
    }

    private static String nameOf(WarehouseView warehouse) {
        return warehouse == null ? null : warehouse.name();
    }
}
