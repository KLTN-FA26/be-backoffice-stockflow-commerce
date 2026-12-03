package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadPlanReleaseReason;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitDistribution;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.LoadNumbers;
import com.stockflow.fulfillment.internal.repository.LoadPlanJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanStore;
import com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.TRUCK_TYPE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Gỡ lô khỏi xe" (kltn-docs 09 BR-40, decision XUAT5-GOLO 04/12/2026) at the service, with a real load plan and real
 * layouts: shipments leave a booked vehicle and its plan, the vehicle stays booked with the layout laid out for what it
 * keeps; refused - and nothing written - for a vehicle that is not booked, a shipment not on its manifest, every shipment
 * of it, a shipment that also sits on another vehicle, a layout that cannot place what is kept, an order that may not ship in
 * parts left half in the plan, and a load or a plan that changed while the layout was calculated. The same through HTTP
 * and the database is {@code FtlDispatchIntegrationTest}'s.
 */
class DispatchShipmentRemovalTest {

    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadStore store = mock(DispatchLoadStore.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final OrderService orders = mock(OrderService.class);
    private final LoadPlanStore planStore = mock(LoadPlanStore.class);
    private final VehicleRelayout relayouts = mock(VehicleRelayout.class);
    private final CarrierJpaRepository carriers = mock(CarrierJpaRepository.class);
    private final ParcelContents contents = mock(ParcelContents.class);
    private final PlanVehicles planVehicles = spy(new PlanVehicles(mock(LoadPlanJpaRepository.class), planStore,
            mock(LoadPlanVehicleJpaRepository.class), mock(LoadPlanPackageJpaRepository.class), loads,
            mock(DispatchLoadShipmentJpaRepository.class), store));
    private final DispatchService service = new DispatchService(loads, mock(DispatchLoadShipmentJpaRepository.class),
            mock(DispatchLoadPackageJpaRepository.class), store, mock(LoadNumbers.class), shipments,
            mock(ShipmentLocks.class), mock(PackageJpaRepository.class), contents, mock(PickJpaRepository.class),
            carriers, mock(ShipmentTimeline.class), mock(ShipmentContext.class), orders, mock(WarehouseService.class),
            mock(IdentityService.class), planVehicles, mock(LeftBehindParcels.class),
            new Waybills(loads, mock(com.stockflow.fulfillment.internal.repository.WaybillChangeJpaRepository.class),
                    mock(jakarta.persistence.EntityManager.class, org.mockito.Mockito.RETURNS_DEEP_STUBS)),
            mock(com.stockflow.fulfillment.internal.repository.WaybillChangeJpaRepository.class),
            mock(com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository.class), relayouts,
            org.springframework.transaction.support.TransactionOperations.withoutTransaction(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final CurrentUser actor = FulfillmentFixtures.user();

    /** A plan's vehicle: its load booked, its plan, its shipments. */
    private record Booked(LoadPlan plan, LoadPlan.Vehicle vehicle, DispatchLoad load, DispatchLoadJpaEntity header,
                          LoadPlanJpaEntity planHeader, Map<UUID, CargoPackage> cartons, Map<UUID, UUID> shipmentOf) { }

    private static VehicleSpec truck(int count) {
        return new VehicleSpec(TRUCK_TYPE, "TRUCK-TEST", VehicleKind.TRUCK, 2000, 1000, 1000, new BigDecimal("1000"),
                count, 0);
    }

    /** A confirmed plan of 1 m cubes, {@code shipmentOf} saying whose each is, on {@code trucks} trucks of two cubes each. */
    private Booked bookedPlan(Map<UUID, UUID> shipmentOf, int trucks, int vehicleIndex) {
        Map<UUID, CargoPackage> cartons = new LinkedHashMap<>();
        shipmentOf.forEach((cube, shipment) -> cartons.put(cube, new CargoPackage(cube.toString(), null, 1000, 1000,
                1000, new BigDecimal("100"), true, "CUBE", null, shipment.toString(), false)));
        VehicleSpec truck = truck(trucks);
        LoadPlan plan = LoadPlan.draft(UUID.randomUUID(), "LP-20261204-0001", UUID.randomUUID(), WAREHOUSE,
                SelectionMode.SINGLE_TYPE, null, LoadPlan.SOURCE_ORDER);
        UUID dispatcher = UUID.randomUUID();
        plan.setInputs(shipmentOf, List.of(TRUCK_TYPE), null, dispatcher, NOW);
        LoadPlanResult result = new LoadPlanner().plan(new LoadPlanRequest(List.copyOf(cartons.values()), List.of(truck),
                SelectionMode.SINGLE_TYPE, List.of(), KitDistribution.AUTO, false, null, 0L, Duration.ofSeconds(2)));
        plan.applyCalculation(result, Map.of(TRUCK_TYPE, truck), UUID::randomUUID, dispatcher, NOW, cartons);
        plan.confirm(dispatcher, NOW, cartons);
        LoadPlan.Vehicle vehicle = plan.activeVehicles().get(vehicleIndex);

        DispatchLoad load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V" + vehicle.seq(), UUID.randomUUID(),
                WAREHOUSE, vehicle.id());
        Set<UUID> here = vehicle.placements().stream().map(LoadPlan.Placed::packageId).collect(Collectors.toSet());
        shipmentOf.entrySet().stream().filter(e -> here.contains(e.getKey())).map(Map.Entry::getValue).distinct()
                .forEach(id -> load.addShipment(new DispatchLoad.ShipmentFacts(id, "SHP-" + id.toString().substring(0, 4),
                        WAREHOUSE, ShipmentStatus.READY_TO_DISPATCH, null), actor.userId(), NOW));
        CarrierJpaEntity ghn = new CarrierJpaEntity(UUID.randomUUID(), "GHN");
        ghn.apply("GHN", "GHN Express", null, null, "ACTIVE");
        load.book(ghn.getId(), "51C-1", "An", null, "WB-1", actor.userId(), NOW);
        DispatchLoadJpaEntity header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        LoadPlanJpaEntity planHeader = new LoadPlanJpaEntity(plan.snapshot());
        planHeader.apply(plan.snapshot(), NOW);
        var ctx = new PlanVehicles.PlanOfLoad(planHeader, plan, vehicle);

        when(loads.findById(load.id())).thenReturn(Optional.of(header));
        when(loads.lockById(load.id())).thenReturn(Optional.of(header));
        var key = mock(DispatchLoadJpaRepository.LoadKey.class);
        when(key.getWarehouseId()).thenReturn(WAREHOUSE);
        when(key.getLoadPlanVehicleId()).thenReturn(vehicle.id());
        when(loads.findKeyById(load.id())).thenReturn(Optional.of(key));
        when(store.load(header)).thenReturn(load);
        doAnswer(call -> {
            DispatchLoadJpaEntity saved = call.getArgument(1);
            saved.apply(call.<DispatchLoad>getArgument(0).snapshot());
            return saved;
        }).when(store).save(any(), any());
        doReturn(ctx).when(planVehicles).read(header);
        doReturn(ctx).when(planVehicles).lock(vehicle.id());
        // The layout of what a vehicle keeps: the planner's own answer, as the service's search would give it.
        doAnswer(call -> {
            java.util.Collection<UUID> kept = call.getArgument(1);
            Map<UUID, CargoPackage> keptCartons = new LinkedHashMap<>();
            kept.forEach(id -> keptCartons.put(id, cartons.get(id)));
            return new VehicleRelayout.Inputs(new LoadPlanRequest(List.copyOf(keptCartons.values()),
                    List.of(truck(1)), SelectionMode.SINGLE_TYPE, List.of(), KitDistribution.AUTO, false, null, 0L,
                    Duration.ofSeconds(2)), keptCartons);
        }).when(relayouts).inputs(any(), any());
        doAnswer(call -> new LoadPlanner().plan(call.<LoadPlanRequest>getArgument(0))).when(relayouts).solve(any());
        // Each cube is one piece of one order line: what the order's partial-shipment check counts.
        doAnswer(call -> {
            java.util.Collection<UUID> ids = call.getArgument(0);
            return ids.stream().map(id -> new ParcelContents.Line(id, UUID.randomUUID(), 1)).toList();
        }).when(contents).of(any());
        return new Booked(plan, vehicle, load, header, planHeader, cartons, shipmentOf);
    }

    private Booked twoShipments(UUID a, UUID b) {
        Map<UUID, UUID> of = new LinkedHashMap<>();
        of.put(UUID.randomUUID(), a);
        of.put(UUID.randomUUID(), b);
        return bookedPlan(of, 1, 0);
    }

    private static Dispatching.ShipmentRemoval removal(Booked v, Long version, UUID... ids) {
        return new Dispatching.ShipmentRemoval(version, List.of(ids), "wrong carrier for this lot");
    }

    @BeforeEach
    void rowsExist() {
        when(shipments.codeOf(any())).thenReturn(Optional.of("SHP-X"));
        when(shipments.findByIdIn(any())).thenAnswer(call -> {
            java.util.Collection<UUID> ids = call.getArgument(0);
            List<ShipmentJpaEntity> rows = new ArrayList<>();
            ids.forEach(id -> rows.add(row(id)));
            return rows;
        });
    }

    private final Map<UUID, ShipmentJpaEntity> rows = new LinkedHashMap<>();
    private final UUID sharedOrder = UUID.randomUUID();
    /** The shipments below belong to one order (they do not, by default: one order each). */
    private boolean oneOrder;

    private ShipmentJpaEntity row(UUID id) {
        return rows.computeIfAbsent(id, k -> {
            Shipment s = Shipment.ready(k, "SO-" + k.toString().substring(0, 4) + "-S1",
                    oneOrder ? sharedOrder : UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE, null, 1, null,
                    actor.userId(), NOW);
            return FulfillmentFixtures.row(s);
        });
    }

    @Test
    @DisplayName("a shipment leaves the booked vehicle and the plan: the load stays VEHICLE_BOOKED with its booking, the "
            + "shipment is off its manifest (no unload row), its parcel is released REMOVED_FROM_VEHICLE, the vehicle keeps "
            + "a layout of the rest; an order with nothing left in the plan is not asked")
    void aShipmentLeavesTheVehicle() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Booked v = twoShipments(a, b);
        long version = v.header().getVersion();

        var detail = service.removeShipments(v.load().id(), removal(v, version, b), actor);

        assertThat(detail.status()).isEqualTo("VEHICLE_BOOKED");
        assertThat(v.load().status()).isEqualTo(LoadStatus.VEHICLE_BOOKED);
        assertThat(v.load().activeShipments()).containsExactly(a);
        assertThat(v.load().pendingUnloads()).isEmpty();
        assertThat(v.load().snapshot().carrierId()).isNotNull();
        assertThat(v.plan().members()).filteredOn(m -> m.shipmentId().equals(b)).singleElement().satisfies(m -> {
            assertThat(m.active()).isFalse();
            assertThat(m.releaseReason()).isEqualTo(LoadPlanReleaseReason.REMOVED_FROM_VEHICLE);
        });
        assertThat(v.vehicle().seq()).isEqualTo(1);
        assertThat(v.plan().activeVehicles().getFirst().placements()).hasSize(1);
        verify(planStore).save(any(), any(), any());
        verify(store).save(v.load(), v.header());
        verify(orders, never()).requirePlanCarriesTheRest(any(), any());
    }

    @Test
    @DisplayName("refused, writing nothing: a vehicle that is not booked, a shipment not on its manifest, every shipment of "
            + "the vehicle")
    void refusedBeforeAnythingIsLaidOut() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Booked v = twoShipments(a, b);
        long version = v.header().getVersion();

        var stranger = refusal(() -> service.removeShipments(v.load().id(), removal(v, version, UUID.randomUUID()), actor));
        assertThat(stranger.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(stranger.fieldErrors()).extracting(f -> f.field()).containsExactly("shipmentIds");
        var all = refusal(() -> service.removeShipments(v.load().id(), removal(v, version, a, b), actor));
        assertThat(all.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(all.getMessage()).contains("cancel its booking or drop it from the plan");

        v.load().cancelBooking("the carrier cancelled", actor.userId(), NOW);
        assertThat(refusal(() -> service.removeShipments(v.load().id(), removal(v, version, b), actor)).errorCode())
                .as("PLANNED again").isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
        verify(store, never()).save(any(), any());
        verify(planStore, never()).save(any(), any(), any());
        verify(relayouts, never()).solve(any());
    }

    @Test
    @DisplayName("a shipment with a parcel on another vehicle of the plan leaves the plan whole or not at all: 409 "
            + "LOAD_REMOVAL_SPLITS_SHIPMENT")
    void aSplitShipmentStays() {
        UUID spanning = UUID.randomUUID();
        UUID small = UUID.randomUUID();
        Map<UUID, UUID> of = new LinkedHashMap<>();
        for (int i = 0; i < 3; i++) {
            of.put(UUID.randomUUID(), spanning);
        }
        of.put(UUID.randomUUID(), small);
        // Four cubes, two per truck: the shipment of three is on both trucks. Take the truck that also carries the small one.
        Booked probe = bookedPlan(of, 2, 0);
        int index = probe.load().activeShipments().contains(small) ? 0 : 1;
        Booked v = bookedPlan(of, 2, index);
        assertThat(v.load().activeShipments()).contains(spanning, small);

        var thrown = refusal(() -> service.removeShipments(v.load().id(), removal(v, v.header().getVersion(), spanning),
                actor));

        assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_REMOVAL_SPLITS_SHIPMENT);
        assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("shipmentIds");
        verify(store, never()).save(any(), any());
    }

    @Test
    @DisplayName("the load or its plan changed while the layout was calculated: 409 OPTIMISTIC_LOCK, nothing written")
    void changedMeanwhile() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Booked v = twoShipments(a, b);
        long version = v.header().getVersion();
        assertThat(refusal(() -> service.removeShipments(v.load().id(), removal(v, version - 1, b), actor)).errorCode())
                .as("a stale load version").isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

        // The plan moves between the read and the write: the version the read took is no longer the plan's.
        doAnswer(call -> {
            org.springframework.test.util.ReflectionTestUtils.setField(v.planHeader(), "version", 7L);
            return new LoadPlanner().plan(call.<LoadPlanRequest>getArgument(0));
        }).when(relayouts).solve(any());
        assertThat(refusal(() -> service.removeShipments(v.load().id(), removal(v, version, b), actor)).errorCode())
                .as("the plan changed").isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        verify(store, never()).save(any(), any());
        verify(planStore, never()).save(any(), any(), any());
    }

    @Test
    @DisplayName("a layout that cannot place what the vehicle keeps: 409 LOAD_PLAN_RELAYOUT_INCOMPLETE, the load unchanged")
    void aLayoutThatCannotPlaceWhatIsKept() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Booked v = twoShipments(a, b);
        doReturn(new LoadPlanner().plan(new LoadPlanRequest(List.of(), List.of(truck(1)), SelectionMode.SINGLE_TYPE,
                List.of(), KitDistribution.AUTO, false, null, 0L, Duration.ofSeconds(2)))).when(relayouts).solve(any());

        var thrown = refusal(() -> service.removeShipments(v.load().id(), removal(v, v.header().getVersion(), b), actor));

        assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_RELAYOUT_INCOMPLETE);
        verify(store, never()).save(any(), any());
    }

    @Test
    @DisplayName("an order that may not ship in parts left half in the plan is 409 ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED - the "
            + "whole call is refused, the dispatcher sends every lot of that order or Sales allow partial shipment")
    void anOrderThatMustLeaveWhole() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        oneOrder = true;
        Booked v = twoShipments(a, b);
        doThrow(new BusinessException(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, "units stay outside the plan"))
                .when(orders).requirePlanCarriesTheRest(any(), any());

        var thrown = refusal(() -> service.removeShipments(v.load().id(), removal(v, v.header().getVersion(), b), actor));

        assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
        assertThat(thrown.getMessage()).startsWith("Shipment ");
        verify(store, never()).save(any(), any());
    }
}
