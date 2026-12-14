package com.stockflow.fulfillment.internal.service;

import com.stockflow.support.TripAssignments;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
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
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A full truckload's vehicle signing (kltn-docs 09 §4.2 step 5, BR-14, BR-15; SCRUM-392): every parcel the plan placed on
 * the vehicle is on board, a shipment is handed over with its vehicle (BR-56; at its LAST vehicle's signature on a plan
 * confirmed before, legacy LP-3), the order is told that goods left,
 * and the plan is DISPATCHED when the last vehicle has left. Every order ships this way (09 BR-08); the rest of dispatch
 * is {@code DispatchServiceTest}'s.
 */
class DispatchVehicleHandoverTest {

    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadStore store = mock(DispatchLoadStore.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final ShipmentLocks locks = mock(ShipmentLocks.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ParcelContents packageLines = mock(ParcelContents.class);
    private final ShipmentTimeline timeline = mock(ShipmentTimeline.class);
    private final OrderService orders = mock(OrderService.class);
    private final PlanVehicles planVehicles = mock(PlanVehicles.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final LeftBehindParcels leftBehind = mock(LeftBehindParcels.class);
    private final HandoverDocuments docs = mock(HandoverDocuments.class);
    private final LoadAssignments assignments = mock(LoadAssignments.class);
    private final DispatchService service = new DispatchService(loads, mock(DispatchLoadShipmentJpaRepository.class),
            mock(DispatchLoadPackageJpaRepository.class), store, mock(TripCodes.class), shipments, locks, packages,
            packageLines, mock(PickJpaRepository.class), mock(VehicleTypeJpaRepository.class), timeline, mock(ShipmentContext.class), orders,
            warehouses, mock(IdentityService.class), planVehicles, leftBehind,
            mock(com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository.class),
            mock(VehicleRelayout.class), org.springframework.transaction.support.TransactionOperations.withoutTransaction(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final CurrentUser actor = FulfillmentFixtures.user();

    @BeforeEach
    void aHandoverService() {
        service.handoverDocuments(docs);
        service.loadAssignments(assignments);
        when(assignments.driverStillEligible(any())).thenReturn(true);
        when(shipments.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(store.save(any(), any())).thenAnswer(call -> {
            DispatchLoadJpaEntity saved = call.getArgument(1);
            saved.apply(call.<DispatchLoad>getArgument(0).snapshot());
            return saved;
        });
    }

    /** One vehicle of a plan, with its load LOADING and the parcels the plan placed on it, scanned or not. */
    private record Vehicle(LoadPlan.Vehicle vehicle, DispatchLoad load, DispatchLoadJpaEntity header) { }

    private Vehicle vehicleLoad(LoadPlan plan, LoadPlan.Vehicle vehicle, UUID shipmentKey, boolean scanAll) {
        return vehicleLoad(plan, vehicle, shipmentKey, scanAll, true);
    }

    /**
     * {@code loading} false: the trip is assigned a vehicle and a driver of the company, as every trip is since XR-2
     * (nobody books, starts loading or scans); true: a trip of before, booked and being scanned.
     */
    private Vehicle vehicleLoad(LoadPlan plan, LoadPlan.Vehicle vehicle, UUID shipmentKey, boolean scanAll,
                                boolean loading) {
        DispatchLoad planned = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V" + vehicle.seq(),
                UUID.randomUUID(), WAREHOUSE, vehicle.id());
        planned.addShipment(new DispatchLoad.ShipmentFacts(shipmentKey, "SHP-" + shipmentKey.toString().substring(0, 4),
                WAREHOUSE, ShipmentStatus.READY_TO_DISPATCH, null), actor.userId(), NOW);
        if (!loading) {
            TripAssignments.assign(planned, "51C-" + vehicle.seq(), "An", null, actor.userId(), NOW);
        }
        DispatchLoad load = loading ? TripAssignments.loading(planned, "51C-" + vehicle.seq(), "An",
                "WB-" + vehicle.seq(), actor.userId(), NOW) : planned;
        if (scanAll) {
            for (LoadPlan.Placed placed : vehicle.placements()) {
                load.scan(UUID.randomUUID(), new DispatchLoad.ParcelFacts(placed.packageId(), "PKG-" + placed.packageId(),
                        PackageStatus.SEALED, new DispatchLoad.ShipmentFacts(shipmentKey, "SHP", WAREHOUSE,
                        ShipmentStatus.READY_TO_DISPATCH, null), null,
                        new DispatchLoad.Placement(true, plan.code(), vehicle.seq(), null)), actor.userId(), NOW);
            }
        }
        DispatchLoadJpaEntity header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        when(loads.lockById(load.id())).thenReturn(Optional.of(header));
        when(store.load(header)).thenReturn(load);
        var key = mock(DispatchLoadJpaRepository.LoadKey.class);
        when(key.getWarehouseId()).thenReturn(WAREHOUSE);
        when(key.getLoadPlanVehicleId()).thenReturn(vehicle.id());
        when(loads.findKeyById(load.id())).thenReturn(Optional.of(key));
        when(loads.findById(load.id())).thenReturn(Optional.of(header));
        LoadPlanJpaEntity planHeader = new LoadPlanJpaEntity(plan.snapshot());
        planHeader.apply(plan.snapshot(), NOW);
        var ctx = new PlanVehicles.PlanOfLoad(planHeader, plan, vehicle);
        when(planVehicles.lock(vehicle.id())).thenReturn(ctx);
        when(planVehicles.read(header)).thenReturn(ctx);
        return new Vehicle(vehicle, load, header);
    }

    private List<PackageJpaEntity> sealedParcels(LoadPlan plan, UUID shipmentId) {
        List<PackageJpaEntity> out = new ArrayList<>();
        int no = 1;
        for (LoadPlan.Member m : plan.members()) {
            PackageJpaEntity parcel = new PackageJpaEntity(m.packageId(), UUID.randomUUID(), no, "PKG-" + no++);
            FulfillmentFixtures.applyCarton(parcel, PackageStatus.SEALED, shipmentId, new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"));
            out.add(parcel);
        }
        org.mockito.Mockito.doAnswer(call -> {
            java.util.Collection<UUID> ids = call.getArgument(0);
            return out.stream().filter(p -> ids.contains(p.getId())).toList();
        }).when(packages).findAllById(any());
        org.mockito.Mockito.doReturn(out).when(packages).findByShipmentIdIn(any());
        return out;
    }

    /**
     * The handover of a vehicle whose document pack was printed and is current: its latest print is the one the
     * dispatcher ticked, every document of it. The pack itself is {@code DocumentPackService}'s and
     * {@code HandoverDocumentsTest}'s.
     */
    private Dispatching.Handover signed(DispatchLoadJpaEntity header) {
        UUID load = header.getId();
        DispatchLoadDocumentPrintJpaEntity print = new DispatchLoadDocumentPrintJpaEntity(UUID.randomUUID(), load, NOW,
                actor.userId(), LoadStatus.ASSIGNED, "hash");
        when(docs.latestPrint(load)).thenReturn(Optional.of(print));
        when(docs.hash(any())).thenReturn("hash");
        when(docs.contents(any(), any(), any())).thenAnswer(call -> new HandoverDocuments.Contents(call.getArgument(0),
                call.getArgument(1), call.getArgument(2), List.of()));
        when(docs.documentsOf(print.getId())).thenReturn(List.of(
                new HandoverDocuments.Doc("MANIFEST", "MANIFEST", "LD-V1"),
                new HandoverDocuments.Doc("LOADING_SHEET", "LOADING_SHEET", "LP #1")));
        return new Dispatching.Handover(header.getVersion(), print.getId(), List.of("MANIFEST", "LOADING_SHEET"),
                null);
    }

    private OrderSummary orderAllowingParts(UUID orderId, ShipmentJpaEntity row) {
        var shipment = new OrderSummary.Shipment(row.getId(), OrderShipmentStatus.HANDED_OVER, BigDecimal.ZERO, NOW, null, null, List.of(), null);
        var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(shipment), true);
        return new OrderSummary(orderId, "SO-0001", UUID.randomUUID(), OrderStatus.SHIPPED, Money.vnd(100_000), List.of(),
                NOW, null, null, null, null, null, null, null, null, WAREHOUSE, NOW, null, lifecycle);
    }

    @Nested
    @DisplayName("an order's full truckload")
    class OrderTruckload {

        private FulfillmentFixtures.PlannedPlan planned;
        private LoadPlan plan;
        private ShipmentJpaEntity row;

        private void confirmedPlan(int cubes, int trucks) {
            planned = FulfillmentFixtures.plannedPlan(cubes, trucks);
            plan = planned.plan();
            plan.confirm(planned.dispatcher(), NOW, planned.cartons());
            Shipment s = Shipment.ready(planned.shipmentId(), "SO-0001-S1", UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE,
                    null, cubes, null, actor.userId(), NOW);
            row = FulfillmentFixtures.row(s);
            when(locks.ordersOf(any())).thenReturn(List.of(row.getOrderId()));
            when(locks.lockOfOrders(any())).thenReturn(List.of(row));
            when(orders.findById(row.getOrderId())).thenReturn(Optional.of(orderAllowingParts(row.getOrderId(), row)));
            when(orders.recordHandover(eq(row.getOrderId()), any())).thenReturn(orderAllowingParts(row.getOrderId(), row));
            when(shipments.findByIdIn(any())).thenReturn(List.of(row));
            when(shipments.findByOrderIdOrderByReadyAtAscIdAsc(row.getOrderId())).thenReturn(List.of(row));
            when(planVehicles.liveLoads(any())).thenReturn(new HashMap<>());
        }

        private void sealedWithContents() {
            List<PackageJpaEntity> parcels = sealedParcels(plan, planned.shipmentId());
            when(packageLines.of(any())).thenReturn(parcels.stream()
                    .map(p -> new ParcelContents.Line(p.getId(), UUID.randomUUID(), 3)).toList());
        }

        @Test
        @DisplayName("a stale version is OPTIMISTIC_LOCK: look at the load again before confirming")
        void staleVersion() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);

            assertThat(refusal(() -> service.handOver(v.load().id(), new Dispatching.Handover(99L, UUID.randomUUID(),
                    List.of(), null), actor)).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(refusal(() -> service.handOver(v.load().id(), new Dispatching.Handover(null, UUID.randomUUID(),
                    List.of(), null), actor)).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }

        @Test
        @DisplayName("documents not ticked do not let the vehicle leave: LOAD_DOCUMENTS_NOT_CONFIRMED naming the "
                + "missing one, no order told; a tick of a document that is not in the print is refused too")
        void notEveryDocumentTicked() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            Dispatching.Handover all = signed(v.header());

            var thrown = refusal(() -> service.handOver(v.load().id(), new Dispatching.Handover(all.version(),
                    all.printId(), List.of("MANIFEST"), null), actor));
            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_DOCUMENTS_NOT_CONFIRMED);
            assertThat(thrown.details()).containsEntry("missing", List.of("LOADING_SHEET"));
            var extra = refusal(() -> service.handOver(v.load().id(), new Dispatching.Handover(all.version(),
                    all.printId(), List.of("MANIFEST", "LOADING_SHEET", "OTHER"), null), actor));
            assertThat(extra.errorCode()).isEqualTo(ErrorCode.LOAD_DOCUMENTS_NOT_CONFIRMED);
            assertThat(extra.details()).containsEntry("unknown", List.of("OTHER"));
            verify(orders, never()).recordGoodsLeft(any(), any(), any());
            verify(orders, never()).recordHandover(any(), any());
            verify(docs, never()).confirm(any(), any(), any(), any());
        }

        @Test
        @DisplayName("XR-2 (contract P2): the driver of an assigned trip is checked again at the handover - stopped, or "
                + "the account no longer of the warehouse: LOAD_DRIVER_NOT_ELIGIBLE, no order told, the trip stays")
        void aDriverNoLongerEligibleKeepsTheTripHome() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            Dispatching.Handover all = signed(v.header());
            org.mockito.Mockito.doThrow(new com.stockflow.common.error.BusinessException(
                    ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE, "the driver left the warehouse"))
                    .when(assignments).requireDriverStillEligible(v.header());

            assertThat(refusal(() -> service.handOver(v.load().id(), all, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);
            assertThat(v.load().status()).isEqualTo(LoadStatus.ASSIGNED);
            verify(orders, never()).recordGoodsLeft(any(), any(), any());
            verify(docs, never()).confirm(any(), any(), any(), any());
        }

        @Test
        @DisplayName("contract P2: the detail of an assigned trip whose driver would now fail the handover's check says "
                + "so before printing (missingForPack DRIVER_NOT_ELIGIBLE); an eligible driver adds nothing")
        void theDetailFlagsADriverNoLongerEligible() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            when(store.load(v.header())).thenReturn(v.load());

            assertThat(service.get(v.load().id()).missingForPack()).doesNotContain("DRIVER_NOT_ELIGIBLE");
            when(assignments.driverStillEligible(v.header())).thenReturn(false);
            assertThat(service.get(v.load().id()).missingForPack()).contains("DRIVER_NOT_ELIGIBLE");
        }

        @Test
        @DisplayName("a trip still PLANNED is not handed over: LOAD_NOT_ASSIGNED")
        void aPlannedTripIsNotHandedOver() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            v.load().unassign("the truck broke down", actor.userId(), NOW);
            v.header().apply(v.load().snapshot());

            assertThat(refusal(() -> service.handOver(v.load().id(), new Dispatching.Handover(v.header().getVersion(),
                    UUID.randomUUID(), List.of(), null), actor)).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_ASSIGNED);
        }

        @Test
        @DisplayName("nothing printed is LOAD_DOCUMENTS_NOT_PRINTED; another print than the latest, or a load that changed "
                + "since its print, is LOAD_DOCUMENTS_OUTDATED with when it was printed")
        void theLatestPrintMustBeCurrent() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            Dispatching.Handover unprinted = signed(v.header());
            when(docs.latestPrint(v.load().id())).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.handOver(v.load().id(), unprinted, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_DOCUMENTS_NOT_PRINTED);

            Dispatching.Handover all = signed(v.header());
            Dispatching.Handover anotherPrint = new Dispatching.Handover(all.version(), UUID.randomUUID(),
                    all.confirmedDocuments(), null);
            var thrown = refusal(() -> service.handOver(v.load().id(), anotherPrint, actor));
            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_DOCUMENTS_OUTDATED);
            assertThat(thrown.details()).containsEntry("printedAt", NOW.toString());

            Dispatching.Handover latest = signed(v.header());
            when(docs.hash(any())).thenReturn("another hash");
            assertThat(refusal(() -> service.handOver(v.load().id(), latest, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_DOCUMENTS_OUTDATED);
            verify(orders, never()).recordGoodsLeft(any(), any(), any());
        }

        @Test
        @DisplayName("a carton whose label waits to be printed again is LABEL_REPRINT_NEEDED, naming it")
        void labelToReprint() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            Dispatching.Handover all = signed(v.header());
            when(docs.labelsToReprint(any())).thenReturn(List.of("SO-1-C1-V2"));

            var thrown = refusal(() -> service.handOver(v.load().id(), all, actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LABEL_REPRINT_NEEDED);
            assertThat(thrown.details()).containsEntry("labelCodes", List.of("SO-1-C1-V2"));
            verify(orders, never()).recordGoodsLeft(any(), any(), any());
        }

        @Test
        @DisplayName("a LOADING trip of before with no plate, driver or waybill number: refused with its own code before "
                + "anything else is read (an assigned trip always has its plate and driver copied)")
        void theVehicleFactsComeFirst() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, true);
            Dispatching.Handover all = signed(v.header());
            org.springframework.test.util.ReflectionTestUtils.setField(v.load(), "vehiclePlate", null);

            assertThat(refusal(() -> service.handOver(v.load().id(), all, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLATE_MISSING);
            verify(docs, never()).latestPrint(any());
        }

        @Test
        @DisplayName("a plan that is no longer CONFIRMED (reopened) does not let its vehicle leave")
        void planMustBeConfirmed() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            plan.reopen("changed", false, actor.userId(), NOW);

            assertThat(refusal(() -> service.handOver(v.load().id(), signed(v.header()), actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
        }

        @Test
        @DisplayName("an assigned trip (XR-2) - nobody scanned or started loading - leaves with the parcels the plan "
                + "placed on it: the partial-shipment check and the left-behind split run first, the driver is checked "
                + "again, loading_started_at is set, package_count is the parcels placed, and every document is ticked")
        void anAssignedTripLeavesByItsDocuments() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            assertThat(v.load().status()).isEqualTo(LoadStatus.ASSIGNED);
            when(planVehicles.completeIfDispatched(any(), eq(plan), any(), any())).thenReturn(true);

            var detail = service.handOver(v.load().id(), signed(v.header()), actor);

            assertThat(detail.status()).isEqualTo("DISPATCHED");
            assertThat(v.load().activeParcels()).as("nothing was scanned").isEmpty();
            assertThat(v.header().getLoadingStartedAt()).as("what the loading step recorded").isEqualTo(NOW);
            assertThat(v.header().getLoadingStartedBy()).isEqualTo(actor.userId());
            assertThat(v.header().getPackageCount()).as("the parcels placed on the vehicle").isEqualTo(2);
            assertThat(v.header().getDispatchedBy()).isEqualTo(actor.userId());
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(orders, leftBehind, docs);
            order.verify(orders).requirePlanCarriesTheRest(eq(row.getOrderId()), any());
            order.verify(leftBehind).splitOff(eq(plan), eq(actor.userId()), eq(NOW));
            order.verify(orders).recordGoodsLeft(eq(row.getOrderId()), eq(NOW), any());
            verify(docs).confirm(any(), eq(java.util.Set.of("MANIFEST", "LOADING_SHEET")), eq(actor.userId()),
                    eq(NOW));
        }

        @Test
        @DisplayName("the order refusing the partial shipment stops a booked vehicle before anything is split or recorded")
        void partialShipmentRefusedBeforeTheSplit() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), false, false);
            org.mockito.Mockito.doThrow(new com.stockflow.common.error.BusinessException(
                    ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, "units stay outside the plan"))
                    .when(orders).requirePlanCarriesTheRest(any(), any());

            var thrown = refusal(() -> service.handOver(v.load().id(), signed(v.header()), actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
            assertThat(thrown.getMessage()).startsWith("Shipment " + row.getCode());
            verify(leftBehind, never()).splitOff(any(), any(), any());
            verify(orders, never()).recordGoodsLeft(any(), any(), any());
            verify(docs, never()).confirm(any(), any(), any(), any());
        }

        @Test
        @DisplayName("a vehicle that was LOADING before the change is confirmed the same way, without asking the order "
                + "or splitting again (its loading step did)")
        void aLegacyLoadingVehicleLeavesByItsDocuments() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true, true);

            service.handOver(v.load().id(), signed(v.header()), actor);

            assertThat(v.load().status()).isEqualTo(LoadStatus.DISPATCHED);
            verify(orders, never()).requirePlanCarriesTheRest(any(), any());
            verify(leftBehind, never()).splitOff(any(), any(), any());
        }

        @Test
        @DisplayName("the only vehicle leaves: the order is told goods left, then the units and the carriage "
                + "of the shipment, which is handed over; then the plan is DISPATCHED")
        void lastVehicleHandsTheShipmentOver() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            when(planVehicles.completeIfDispatched(any(), eq(plan), any(), any())).thenReturn(true);

            var detail = service.handOver(v.load().id(), signed(v.header()), actor);

            assertThat(v.load().status()).isEqualTo(LoadStatus.DISPATCHED);
            assertThat(detail.status()).isEqualTo("DISPATCHED");
            verify(orders).recordGoodsLeft(eq(row.getOrderId()), eq(NOW), any());
            ArgumentCaptor<ShipmentHandover> told = ArgumentCaptor.forClass(ShipmentHandover.class);
            verify(orders).recordHandover(eq(row.getOrderId()), told.capture());
            assertThat(told.getValue().lines()).hasSize(2).allSatisfy(l -> assertThat(l.quantity()).isEqualTo(3));
            assertThat(told.getValue().carriage().shipmentCode()).isEqualTo(row.getCode());
            assertThat(told.getValue().carriage().packageCount()).isEqualTo(2);
            assertThat(row.getStatus()).isEqualTo(ShipmentStatus.HANDED_OVER);
            assertThat(row.getLoadId()).isEqualTo(v.load().id());
            verify(timeline).record(any(Shipment.class), eq(ShipmentStatus.READY_TO_DISPATCH), any(OrderSummary.class),
                    eq(null), eq("LD-V1"));
            verify(planVehicles).completeIfDispatched(any(), eq(plan), eq(NOW), any());
        }

        @Test
        @DisplayName("a vehicle already DISPATCHED answers as it is: nothing is told to any order again")
        void signedTwice() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            Dispatching.Handover signature = signed(v.header());
            service.handOver(v.load().id(), signature, actor);
            org.mockito.Mockito.clearInvocations(orders);

            assertThat(service.handOver(v.load().id(), signature, actor).status()).isEqualTo("DISPATCHED");

            verify(orders, never()).recordGoodsLeft(any(), any(), any());
            verify(orders, never()).recordHandover(any(), any());
        }

        @Test
        @DisplayName("the order's refusal of the handover reaches the dispatcher with its code, naming the shipment")
        void orderRefusalOfTheHandoverIsNamed() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            org.mockito.Mockito.doThrow(new com.stockflow.common.error.BusinessException(
                    ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, "part of the order stays behind"))
                    .when(orders).recordHandover(any(), any());

            var thrown = refusal(() -> service.handOver(v.load().id(), signed(v.header()), actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
            assertThat(thrown.getMessage()).startsWith("Shipment " + row.getCode() + ": part of the order stays behind");
            assertThat(thrown.fieldErrors()).extracting(f -> f.field()).contains("shipmentCode");
            assertThat(thrown.getCause()).isInstanceOf(com.stockflow.common.error.BusinessException.class);
        }

        @Test
        @DisplayName("a shipment whose parcels record no contents leaves as the whole order")
        void wholeOrderHandover() {
            confirmedPlan(2, 1);
            sealedParcels(plan, planned.shipmentId());
            when(packageLines.of(any())).thenReturn(List.of());
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            when(orders.markShipped(eq(row.getOrderId()), any(), any()))
                    .thenReturn(orderAllowingParts(row.getOrderId(), row));

            service.handOver(v.load().id(), signed(v.header()), actor);

            verify(orders).markShipped(row.getOrderId(), NOW, actor.userId());
            verify(orders, never()).recordHandover(any(), any());
            assertThat(row.isWholeOrderHandover()).isTrue();
            assertThat(row.getStatus()).isEqualTo(ShipmentStatus.HANDED_OVER);
        }

        @Test
        @DisplayName("BR-56: the shipment split per vehicle at confirmation leaves with its own vehicle - the other one "
                + "still waits, and counts as leaving with the plan for the order's partial check")
        void eachShipmentLeavesWithItsVehicle() {
            confirmedPlan(4, 2);
            LoadPlan.Vehicle first = plan.activeVehicles().get(0);
            LoadPlan.Vehicle second = plan.activeVehicles().get(1);
            // What ShipmentsPerVehicle did at the confirmation: vehicle 2's cartons are a shipment of their own.
            Shipment split = Shipment.ready(UUID.randomUUID(), "SO-0001-S2", row.getOrderId(), row.getPackId(),
                    WAREHOUSE, null, 2, "split", actor.userId(), NOW);
            ShipmentJpaEntity row2 = FulfillmentFixtures.row(split);
            List<UUID> onSecond = second.placements().stream().map(LoadPlan.Placed::packageId).toList();
            plan.moveToShipment(onSecond, row2.getId());
            List<PackageJpaEntity> parcels = sealedParcels(plan, planned.shipmentId());
            parcels.stream().filter(p -> onSecond.contains(p.getId())).forEach(p -> p.moveToShipment(row2.getId()));
            when(packageLines.of(any())).thenReturn(parcels.stream()
                    .map(p -> new ParcelContents.Line(p.getId(), UUID.randomUUID(), 3)).toList());
            when(locks.lockOfOrders(any())).thenReturn(List.of(row, row2));
            when(shipments.findByIdIn(any())).thenReturn(List.of(row, row2));
            Vehicle one = vehicleLoad(plan, first, row.getId(), false, false);
            Vehicle two = vehicleLoad(plan, second, row2.getId(), false, false);

            service.handOver(one.load().id(), signed(one.header()), actor);

            assertThat(row.getStatus()).as("handed over with its vehicle").isEqualTo(ShipmentStatus.HANDED_OVER);
            assertThat(row.getLoadId()).isEqualTo(one.load().id());
            assertThat(row2.getStatus()).as("its vehicle has not left").isEqualTo(ShipmentStatus.READY_TO_DISPATCH);
            ArgumentCaptor<ShipmentHandover> told = ArgumentCaptor.forClass(ShipmentHandover.class);
            verify(orders).recordHandover(eq(row.getOrderId()), told.capture());
            assertThat(told.getValue().shipmentId()).isEqualTo(row.getId());
            assertThat(told.getValue().carriage().packageCount()).isEqualTo(2);
            assertThat(told.getValue().leavingWith()).as("the other shipment still in the plan")
                    .hasSize(2).allSatisfy(l -> assertThat(l.quantity()).isEqualTo(3));
            verify(planVehicles, never()).liveLoads(any());
            org.mockito.Mockito.clearInvocations(orders);

            service.handOver(two.load().id(), signed(two.header()), actor);

            assertThat(row2.getStatus()).isEqualTo(ShipmentStatus.HANDED_OVER);
            assertThat(row2.getLoadId()).isEqualTo(two.load().id());
            verify(orders).recordHandover(eq(row.getOrderId()), told.capture());
            assertThat(told.getValue().shipmentId()).isEqualTo(row2.getId());
            assertThat(told.getValue().leavingWith()).as("nothing of the order left in the plan").isEmpty();
        }

        @Test
        @DisplayName("legacy LP-3 (a plan confirmed before BR-56): a shipment on two vehicles stays waiting at the first "
                + "signature and leaves at the second")
        void shipmentLeavesAtItsLastVehicle() {
            confirmedPlan(4, 2);
            sealedWithContents();
            LoadPlan.Vehicle first = plan.activeVehicles().get(0);
            LoadPlan.Vehicle second = plan.activeVehicles().get(1);
            Vehicle one = vehicleLoad(plan, first, planned.shipmentId(), true);
            Vehicle two = vehicleLoad(plan, second, planned.shipmentId(), true);
            Map<UUID, DispatchLoadJpaEntity> live = new HashMap<>();
            live.put(first.id(), one.header());
            live.put(second.id(), two.header());
            when(planVehicles.liveLoads(any())).thenReturn(live);

            service.handOver(one.load().id(), signed(one.header()), actor);

            assertThat(one.load().status()).isEqualTo(LoadStatus.DISPATCHED);
            assertThat(row.getStatus()).as("its other vehicle has not left").isEqualTo(ShipmentStatus.READY_TO_DISPATCH);
            verify(orders).recordGoodsLeft(eq(row.getOrderId()), any(), any());
            verify(orders, never()).recordHandover(any(), any());

            service.handOver(two.load().id(), signed(two.header()), actor);

            assertThat(row.getStatus()).isEqualTo(ShipmentStatus.HANDED_OVER);
            verify(orders).recordHandover(eq(row.getOrderId()), any());
        }

        @Test
        @DisplayName("a shipment on the manifest no longer waiting for dispatch is PACKAGE_NOT_READY: it cannot leave")
        void shipmentMustStillWait() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            ShipmentJpaEntity cancelled = FulfillmentFixtures.rowIn(ShipmentStatus.CANCELLED);
            org.springframework.test.util.ReflectionTestUtils.setField(cancelled, "id", planned.shipmentId());
            when(locks.lockOfOrders(any())).thenReturn(List.of(cancelled));

            assertThat(refusal(() -> service.handOver(v.load().id(), signed(v.header()), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKAGE_NOT_READY);
        }

        @Test
        @DisplayName("the order's gate (hold, unpaid, partial) refuses the vehicle, naming the shipment, before anything is handed over")
        void orderGateNamesTheShipment() {
            confirmedPlan(2, 1);
            sealedWithContents();
            Vehicle v = vehicleLoad(plan, plan.activeVehicles().getFirst(), planned.shipmentId(), true);
            org.mockito.Mockito.doThrow(new com.stockflow.common.error.BusinessException(
                    ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED, "units stay outside the plan"))
                    .when(orders).recordGoodsLeft(any(), any(), any());

            var thrown = refusal(() -> service.handOver(v.load().id(), signed(v.header()), actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
            assertThat(thrown.getMessage()).startsWith("Shipment " + row.getCode() + ": units stay outside the plan");
            verify(orders, never()).recordHandover(any(), any());
        }
    }
}
