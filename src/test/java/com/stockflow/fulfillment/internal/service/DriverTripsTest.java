package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.Journey;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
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
import com.stockflow.support.TripAssignments;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Chuyến của tôi" (kltn-docs 09 §2, §4.5; delivery round P4): a driver sees their own trips only - another driver's,
 * or one no longer theirs, is LOAD_NOT_FOUND - and a stop carries what the delivery needs (order number, customer,
 * address, receiver, cartons per SKU with the product's name) and nothing of prices or stock.
 */
class DriverTripsTest {

    private static final Instant NOW = Instant.parse("2026-12-11T09:00:00Z");
    private static final UUID HCM = UUID.randomUUID();

    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadShipmentJpaRepository members = mock(DispatchLoadShipmentJpaRepository.class);
    private final DispatchLoadStore store = mock(DispatchLoadStore.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ParcelContents contents = mock(ParcelContents.class);
    private final TrackingMilestoneJpaRepository milestones = mock(TrackingMilestoneJpaRepository.class);
    private final VehicleJpaRepository vehicles = mock(VehicleJpaRepository.class);
    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    private final PlanVehicles planVehicles = mock(PlanVehicles.class);
    private final OrderService orders = mock(OrderService.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final ProductService products = mock(ProductService.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final DeliveryRecords deliveries = mock(DeliveryRecords.class);
    private final TripJourneys journeys = new TripJourneys(loads, store, shipments, milestones, clock);
    private final DriverTrips trips = new DriverTrips(loads, members, store, shipments, packages, contents, milestones,
            vehicles, vehicleTypes, planVehicles, journeys, orders, customers, products, warehouses, identities,
            deliveries, org.springframework.transaction.support.TransactionOperations.withoutTransaction(), clock);

    private DispatchLoad load;
    private DispatchLoadJpaEntity header;
    private ShipmentJpaEntity shipment;
    private UUID driver;

    @BeforeEach
    void aTripOutWithOneStopOfTwoSkus() {
        load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "SFC-HCM-261211-001-4", UUID.randomUUID(), HCM,
                UUID.randomUUID());
        Shipment ready = Shipment.ready(UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(), UUID.randomUUID(), HCM,
                UUID.randomUUID(), 3, null, UUID.randomUUID(), NOW.minusSeconds(7200));
        load.addShipment(new DispatchLoad.ShipmentFacts(ready.id(), ready.code(), HCM, ShipmentStatus.READY_TO_DISPATCH,
                null), UUID.randomUUID(), NOW.minusSeconds(7200));
        TripAssignments.assign(load, "51C-1", "Tai", "0912000001", UUID.randomUUID(), NOW.minusSeconds(7200));
        load.handOver(new DispatchLoad.Handover(null), Map.of(ready.id(), Set.of(UUID.randomUUID())),
                UUID.randomUUID(), NOW.minusSeconds(3600));
        ready.handOver(load.id(), false, UUID.randomUUID(), NOW.minusSeconds(3600));
        driver = load.assignment().driverUserId();
        header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        shipment = FulfillmentFixtures.row(ready);

        when(loads.findById(load.id())).thenReturn(Optional.of(header));
        when(store.load(header)).thenReturn(load);
        when(shipments.findByIdIn(anyCollection())).thenReturn(List.of(shipment));

        OrderSummary order = mock(OrderSummary.class);
        UUID customer = UUID.randomUUID();
        when(order.orderNumber()).thenReturn("SO-20261211-000001");
        when(order.customerId()).thenReturn(customer);
        when(order.shippingAddress()).thenReturn(new OrderSummary.AddressSummary("Chị Lan", "0909000111",
                "12 Lê Lợi", null, null, "Phường Bến Nghé", null, "TP. Hồ Chí Minh", "VN", null, null));
        when(orders.findAllById(Set.of(shipment.getOrderId()))).thenReturn(Map.of(shipment.getOrderId(), order));
        when(customers.fullNames(Set.of(customer))).thenReturn(Map.of(customer, "Công ty In Bao Bì A"));

        // Three cartons: two of CUP-A, one of CUP-B, all placed on this vehicle; a fourth placed on another.
        List<PackageJpaEntity> cartons = Arrays.asList(carton("PKG-1"), carton("PKG-2"), carton("PKG-3"),
                carton("PKG-4"));
        when(packages.findByShipmentIdIn(anyCollection())).thenReturn(cartons);
        PlanVehicles.PlanOfLoad plan = mock(PlanVehicles.PlanOfLoad.class);
        when(plan.placedHere()).thenReturn(Set.of(cartons.get(0).getId(), cartons.get(1).getId(),
                cartons.get(2).getId()));
        when(planVehicles.read(header)).thenReturn(plan);
        when(contents.cartons(anyCollection())).thenReturn(Map.of(
                cartons.get(0).getId(), new ParcelContents.Carton("CUP-A", 50, null),
                cartons.get(1).getId(), new ParcelContents.Carton("CUP-A", 50, null),
                cartons.get(2).getId(), new ParcelContents.Carton("CUP-B", 50, null)));
        when(products.variantNamesOf(Set.of("CUP-A", "CUP-B"))).thenReturn(Map.of("CUP-A", "Ly giấy 12oz",
                "CUP-B", "Ly giấy 16oz"));

        when(warehouses.findWarehouse(HCM)).thenReturn(Optional.of(new WarehouseView(HCM, "HCM", "Kho HCM",
                "1 Nguyễn Văn Linh", true)));
        VehicleJpaEntity vehicle = new VehicleJpaEntity(load.assignment().vehicleId(), HCM);
        UUID type = UUID.randomUUID();
        vehicle.apply("51C-1", "51C1", type, "AVAILABLE", null);
        when(vehicles.findAllById(any())).thenReturn(List.of(vehicle));
        VehicleTypeJpaEntity truck = mock(VehicleTypeJpaEntity.class);
        when(truck.getId()).thenReturn(type);
        when(truck.getName()).thenReturn("Xe tải 2,5 tấn");
        when(vehicleTypes.findAllById(any())).thenReturn(List.of(truck));
    }

    private PackageJpaEntity carton(String label) {
        PackageJpaEntity row = new PackageJpaEntity(UUID.randomUUID(), UUID.randomUUID(), 1, label);
        FulfillmentFixtures.applyCarton(row, PackageStatus.SEALED, shipment == null ? null : shipment.getId(),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN);
        return row;
    }

    private static CurrentUser driverOf(UUID id) {
        return new CurrentUser(id, "taixe", Set.of(Role.DRIVER), Set.of(), DataScope.WAREHOUSE, Set.of(), Set.of());
    }

    private static ErrorCode code(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("the trip's driver reads it: vehicle and type, warehouse, what may be tapped, and one stop with the "
            + "order, customer, address, receiver and the cartons on this vehicle per SKU with the product's name")
    void theDriverReadsTheirTrip() {
        DriverTrips.DriverTripDetail detail = trips.detail(load.id(), driverOf(driver));
        assertThat(detail.status()).isEqualTo("DISPATCHED");
        assertThat(detail.vehiclePlate()).isEqualTo("51C-1");
        assertThat(detail.vehicleTypeName()).isEqualTo("Xe tải 2,5 tấn");
        assertThat(detail.warehouseName()).isEqualTo("Kho HCM");
        assertThat(detail.warehouseAddress()).isEqualTo("1 Nguyễn Văn Linh");
        assertThat(detail.canDepart()).isTrue();
        assertThat(detail.canReturn()).as("not departed yet").isFalse();
        assertThat(detail.pendingShipmentCodes()).containsExactly(shipment.getCode());
        assertThat(detail.milestones()).isEmpty();
        assertThat(detail.stops()).singleElement().satisfies(stop -> {
            assertThat(stop.shipmentCode()).isEqualTo(shipment.getCode());
            assertThat(stop.orderNumber()).isEqualTo("SO-20261211-000001");
            assertThat(stop.customerName()).isEqualTo("Công ty In Bao Bì A");
            assertThat(stop.deliveryAddress()).isEqualTo("12 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh");
            assertThat(stop.receiverName()).isEqualTo("Chị Lan");
            assertThat(stop.receiverPhone()).isEqualTo("0909000111");
            assertThat(stop.status()).isEqualTo("HANDED_OVER");
            assertThat(stop.canArrive()).as("not departed yet").isFalse();
            assertThat(stop.cartonCount()).as("the cartons placed on this vehicle").isEqualTo(3);
            assertThat(stop.lines()).containsExactly(new DriverTrips.Line("CUP-A", "Ly giấy 12oz", 2),
                    new DriverTrips.Line("CUP-B", "Ly giấy 16oz", 1));
        });
        assertThat(Arrays.stream(DriverTrips.Stop.class.getRecordComponents()).map(c -> c.getName().toLowerCase())
                .filter(n -> n.contains("price") || n.contains("amount") || n.contains("stock")))
                .as("no price, amount or stock on a stop (09 §2)").isEmpty();
    }

    @Test
    @DisplayName("another driver's trip, or a trip the driver no longer drives (unassigned, cancelled), is "
            + "LOAD_NOT_FOUND - as is none")
    void onlyTheirOwnTrips() {
        assertThat(code(() -> trips.detail(load.id(), driverOf(UUID.randomUUID())))).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        assertThat(code(() -> trips.detail(UUID.randomUUID(), driverOf(driver)))).isEqualTo(ErrorCode.LOAD_NOT_FOUND);

        DispatchLoad cancelled = DispatchLoad.planFullTruckload(UUID.randomUUID(), "SFC-HCM-261211-002-1",
                UUID.randomUUID(), HCM, UUID.randomUUID());
        TripAssignments.assign(cancelled, "51C-2", "Tai", null, UUID.randomUUID(), NOW);
        cancelled.cancel("plan reopened", UUID.randomUUID(), NOW);
        DispatchLoadJpaEntity row = new DispatchLoadJpaEntity(cancelled.snapshot());
        row.apply(cancelled.snapshot());
        when(loads.findById(cancelled.id())).thenReturn(Optional.of(row));
        assertThat(code(() -> trips.detail(cancelled.id(), driverOf(cancelled.assignment().driverUserId()))))
                .as("a cancelled trip keeps its crew as history, but is not the driver's any more")
                .isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        assertThat(DriverTrips.VISIBLE).containsExactlyInAnyOrder(LoadStatus.ASSIGNED, LoadStatus.DISPATCHED,
                LoadStatus.COMPLETED);
    }

    @Test
    @DisplayName("the list asks for the caller's trips only: current = ASSIGNED and DISPATCHED, done = COMPLETED in the "
            + "last 30 days; another scope is VALIDATION_FAILED")
    void theListIsTheCallersOwn() {
        when(loads.findByDriverUserIdAndStatusIn(eq(driver), anyCollection())).thenReturn(List.of(header));
        when(members.findByLoadIdInAndActiveTrue(anyCollection())).thenReturn(List.of());
        when(members.countParcelsOnLoads(anyCollection())).thenReturn(List.of());
        when(milestones.findByLoadIdInOrderByRecordedAtAscIdAsc(anyCollection())).thenReturn(List.of());
        when(warehouses.findWarehouses(anyCollection())).thenReturn(Map.of(HCM, new WarehouseView(HCM, "HCM",
                "Kho HCM", "1 Nguyễn Văn Linh", true)));

        assertThat(trips.list(null, driverOf(driver))).singleElement().satisfies(row -> {
            assertThat(row.loadId()).isEqualTo(load.id());
            assertThat(row.status()).isEqualTo("DISPATCHED");
            assertThat(row.packageCount()).as("the cartons it left with").isEqualTo(1);
            assertThat(row.warehouseName()).isEqualTo("Kho HCM");
            assertThat(row.vehicleTypeName()).isEqualTo("Xe tải 2,5 tấn");
            assertThat(row.assignedAt()).isNotNull();
        });
        verify(loads).findByDriverUserIdAndStatusIn(driver, List.of(LoadStatus.ASSIGNED, LoadStatus.DISPATCHED));

        assertThat(trips.list("done", driverOf(driver))).isEmpty();
        verify(loads).findByDriverUserIdAndStatusAndCompletedAtGreaterThanEqualOrderByCompletedAtDescIdDesc(driver,
                LoadStatus.COMPLETED, NOW.minus(Duration.ofDays(30)));

        assertThat(code(() -> trips.list("all", driverOf(driver)))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        verify(loads, never()).findAll();
    }

    @Test
    @DisplayName("each tap answers the trip as it then is: DEPARTED makes the stop arrivable")
    void aTapAnswersTheTrip() {
        when(loads.lockById(load.id())).thenReturn(Optional.of(header));
        when(loads.saveAndFlush(header)).thenReturn(header);
        List<com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity> recorded =
                new java.util.ArrayList<>();
        when(milestones.findByLoadIdOrderByRecordedAtAscIdAsc(load.id())).thenAnswer(i -> List.copyOf(recorded));
        when(milestones.saveAndFlush(any())).thenAnswer(i -> {
            recorded.add(i.getArgument(0));
            return i.getArgument(0);
        });
        when(identities.displayNames(anyCollection())).thenReturn(Map.of(driver, "Tài xế A"));

        DriverTrips.DriverTripDetail after = trips.departed(load.id(), header.getVersion(), driverOf(driver));
        assertThat(after.departedAt()).isEqualTo(NOW);
        assertThat(after.canDepart()).isFalse();
        assertThat(after.stops()).singleElement().satisfies(stop -> assertThat(stop.canArrive()).isTrue());
        assertThat(after.milestones()).singleElement().isEqualTo(new DriverTrips.Milestone(
                Journey.Milestone.DEPARTED.name(), null, NOW, "Tài xế A", false));
    }
}
