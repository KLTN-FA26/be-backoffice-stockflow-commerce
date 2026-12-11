package com.stockflow.fulfillment.internal.service;

import com.stockflow.support.TripAssignments;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadPackageJpaEntity;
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
import com.stockflow.support.WithCurrentUser;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.OTHER_WAREHOUSE;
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
 * Dispatch of a load plan's vehicles (kltn-docs 09 §4.2 step 5, BR-03, BR-14): reading loads, scanning parcels onto a
 * vehicle, its booking and the start of loading, unloading, and the printable manifest. Every order ships as a full
 * truckload (09 BR-08), so every load here is a plan's vehicle, except the history of the parcel shipping that was
 * removed. The load's own rules are {@code DispatchLoadTest}'s; a vehicle's signature is
 * {@code DispatchVehicleHandoverTest}'s.
 */
class DispatchServiceTest {

    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadShipmentJpaRepository members = mock(DispatchLoadShipmentJpaRepository.class);
    private final DispatchLoadPackageJpaRepository loaded = mock(DispatchLoadPackageJpaRepository.class);
    private final DispatchLoadStore store = mock(DispatchLoadStore.class);
    private final TripCodes tripCodes = new TripCodes(com.stockflow.support.TripAssignments.counterOf(1), "SFC");
    private final LoadAssignments assignments = mock(LoadAssignments.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final ShipmentLocks locks = mock(ShipmentLocks.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ParcelContents packageLines = mock(ParcelContents.class);
    private final PickJpaRepository picks = mock(PickJpaRepository.class);
    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    private final ShipmentTimeline timeline = mock(ShipmentTimeline.class);
    private final ShipmentContext context = mock(ShipmentContext.class);
    private final OrderService orders = mock(OrderService.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final PlanVehicles planVehicles = mock(PlanVehicles.class);
    private final LeftBehindParcels leftBehind = mock(LeftBehindParcels.class);
    private final com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository milestones =
            mock(com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository.class);
    private final DispatchService service = new DispatchService(loads, members, loaded, store, tripCodes, shipments, locks,
            packages, packageLines, picks, vehicleTypes, timeline, context, orders, warehouses, identities, planVehicles,
            leftBehind, milestones,
            mock(VehicleRelayout.class), org.springframework.transaction.support.TransactionOperations.withoutTransaction(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final CurrentUser actor = FulfillmentFixtures.user();
    private DispatchLoad load;
    private DispatchLoadJpaEntity header;

    @BeforeEach
    void aVehicleBeingLoaded() {
        when(warehouses.findWarehouse(WAREHOUSE)).thenReturn(Optional.of(
                new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));
        service.loadAssignments(assignments);
        // A trip of before (booked outside the system, being loaded): the reads below are the same for an assigned one.
        load = TripAssignments.loading(DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-20261022-0001",
                UUID.randomUUID(), WAREHOUSE, UUID.randomUUID()), "51C-123.45", "Driver Binh",
                TripAssignments.LEGACY_WAYBILL, actor.userId(), NOW.minusSeconds(600));
        header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        when(loads.lockById(load.id())).thenReturn(Optional.of(header));
        when(loads.findById(load.id())).thenReturn(Optional.of(header));
        when(store.load(header)).thenReturn(load);
        // The store writes the rows and copies the load's state onto its header, as DispatchLoadStore.save does.
        when(store.save(any(), any())).thenAnswer(call -> {
            DispatchLoadJpaEntity saved = call.getArgument(1);
            saved.apply(call.<DispatchLoad>getArgument(0).snapshot());
            return saved;
        });
        when(shipments.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(shipments.findByIdIn(any())).thenReturn(List.of());
    }

    private ShipmentJpaEntity shipmentRow() {
        Shipment s = Shipment.ready(UUID.randomUUID(), "SO-" + (int) (Math.random() * 9000 + 1000) + "-S1",
                UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE, UUID.randomUUID(), 1, null, actor.userId(),
                NOW.minusSeconds(3600));
        return FulfillmentFixtures.row(s);
    }

    private PackageJpaEntity parcelOf(ShipmentJpaEntity shipment, int no) {
        return FulfillmentFixtures.parcel(shipment.getId(), no, "40", "30", "25", "5");
    }

    private void shipmentsFound(ShipmentJpaEntity... rows) {
        when(shipments.findByIdIn(any())).thenReturn(List.of(rows));
        when(shipments.findAllById(any())).thenReturn(List.of(rows));
    }

    /** The shipment on the vehicle's manifest, as the plan's confirmation puts it there. */
    private void onManifest(ShipmentJpaEntity row) {
        shipmentsFound(row);
        load.addShipment(new DispatchLoad.ShipmentFacts(row.getId(), row.getCode(), WAREHOUSE,
                ShipmentStatus.READY_TO_DISPATCH, null), actor.userId(), NOW.minusSeconds(300));
    }

    private OrderSummary orderWithShipment(ShipmentJpaEntity row, boolean allowPartial, int quantity) {
        var shipment = new OrderSummary.Shipment(row.getId(), OrderShipmentStatus.HANDED_OVER, BigDecimal.ZERO, NOW, null, null, List.of(), null);
        var line = new OrderSummary.LineSummary(UUID.randomUUID(), "SKU-A", quantity, Money.vnd(10_000), Money.vnd(100_000),
                List.of());
        var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(shipment), allowPartial);
        return new OrderSummary(row.getOrderId(), "SO-0001", UUID.randomUUID(), OrderStatus.SHIPPED, Money.vnd(100_000),
                List.of(line), NOW, null, null, null, null, null, null, null, null, WAREHOUSE, NOW, null,
                lifecycle);
    }

    @Nested
    @DisplayName("reading")
    class Reading {

        @Test
        @DisplayName("a load that does not exist is LOAD_NOT_FOUND; one of another warehouse is OUT_OF_DATA_SCOPE")
        void getRefusals() {
            assertThat(refusal(() -> service.get(UUID.randomUUID())).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.get(load.id())).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        @Test
        @DisplayName("an unknown status filter is UNSUPPORTED_PARAMETER; another warehouse is OUT_OF_DATA_SCOPE")
        void listFilters() {
            assertThat(refusal(() -> service.list(null, "DONE", null, 0, 20)).errorCode())
                    .isEqualTo(ErrorCode.UNSUPPORTED_PARAMETER);
            WithCurrentUser.run(FulfillmentFixtures.userOf(WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.list(OTHER_WAREHOUSE, null, null, 0, 20)).errorCode())
                            .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        @Test
        @DisplayName("a page of loads shows each one's status, plate and waybill number")
        void listRows() {
            when(loads.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                    any(org.springframework.data.domain.Pageable.class)))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(header),
                            org.springframework.data.domain.PageRequest.of(0, 20), 1));
            var parcels = mock(DispatchLoadShipmentJpaRepository.LoadParcelCount.class);
            when(parcels.getLoadId()).thenReturn(header.getId());
            when(parcels.getParcels()).thenReturn(6L);
            when(members.countParcelsOnLoads(any())).thenReturn(List.of(parcels));
            var page = service.list(WAREHOUSE, "loading", "LD-", 0, 20);

            assertThat(page.items()).singleElement().satisfies(row -> {
                assertThat(row.expectedPackageCount()).isEqualTo(6);
                assertThat(row.packageCount()).isZero();
                assertThat(row.waybillNo()).isEqualTo(TripAssignments.LEGACY_WAYBILL);
                assertThat(row.status()).isEqualTo("LOADING");
                assertThat(row.vehiclePlate()).isEqualTo("51C-123.45");
            });
        }

        @Test
        @DisplayName("the detail of an open load lists its shipments with their parcels and which are loaded")
        void detailOfAnOpenLoad() {
            ShipmentJpaEntity row = shipmentRow();
            PackageJpaEntity parcel = parcelOf(row, 1);
            onManifest(row);
            when(packages.findByShipmentIdIn(any())).thenReturn(List.of(parcel));

            DispatchLoadJpaEntity current = header;
            var detail = service.get(load.id());

            assertThat(current.getCode()).isEqualTo(detail.code());
            assertThat(detail.shipments()).singleElement().satisfies(s -> {
                assertThat(s.packageCount()).isEqualTo(1);
                assertThat(s.loadedCount()).isZero();
            });
            assertThat(detail.expectedPackageCount()).isEqualTo(1);
            assertThat(detail.waybillNo()).isEqualTo(TripAssignments.LEGACY_WAYBILL);
        }

        @Test
        @DisplayName("each parcel of the detail carries its LPN (the label barcode), null when the row has none")
        void detailCarriesTheLpn() throws Exception {
            ShipmentJpaEntity row = shipmentRow();
            PackageJpaEntity withLpn = parcelOf(row, 1);
            PackageJpaEntity withoutLpn = parcelOf(row, 2);
            var field = PackageJpaEntity.class.getDeclaredField("lpn");
            field.setAccessible(true);
            field.set(withLpn, "LPN-20261117-000008");
            onManifest(row);
            when(packages.findByShipmentIdIn(any())).thenReturn(List.of(withLpn, withoutLpn));

            var parcels = service.get(load.id()).shipments().getFirst().packages();

            assertThat(parcels).extracting(Dispatching.LoadParcel::labelCode, Dispatching.LoadParcel::lpn)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple("PKG-1", "LPN-20261117-000008"),
                    org.assertj.core.groups.Tuple.tuple("PKG-2", null));
        }
    }

    @Nested
    @DisplayName("scanning parcels onto the vehicle")
    class Scanning {

        private ShipmentJpaEntity row;
        private PackageJpaEntity parcel;

        @BeforeEach
        void aShipmentOnTheLoad() {
            row = shipmentRow();
            parcel = parcelOf(row, 1);
            onManifest(row);
            when(packages.findByLabelCode("PKG-1")).thenReturn(Optional.of(parcel));
            when(shipments.findById(row.getId())).thenReturn(Optional.of(row));
            when(planVehicles.placement(any(), any())).thenReturn(
                    new DispatchLoad.Placement(true, "LP-20261022-0001", 1, null));
        }

        @Test
        @DisplayName("a parcel the plan placed on the vehicle, of a shipment on the manifest, is loaded and the load saved")
        void loadsTheParcel() {
            var detail = service.scan(load.id(), UUID.randomUUID(), " PKG-1 ", actor);

            assertThat(detail.loadedPackageCount()).isEqualTo(1);
            assertThat(load.activeParcels()).extracting(DispatchLoad.Loaded::packageId).containsExactly(parcel.getId());
            verify(store).save(load, header);
            // Scanning no longer locks the order (decision 04/12/2026): it locks when the first vehicle carrying it
            // is handed over.
            verify(orders, never()).recordLoadingStarted(any());
        }

        @Test
        @DisplayName("a refused scan does not lock the order: it is told nothing")
        void refusedScanLocksNothing() {
            when(packages.findByLabelCode(any())).thenReturn(Optional.empty());
            refusal(() -> service.scan(load.id(), UUID.randomUUID(), "PKG-9", actor));
            verify(orders, never()).recordLoadingStarted(any());
        }

        @Test
        @DisplayName("a label typed in lower case is found by its upper-case form")
        void caseInsensitiveLabel() {
            when(packages.findByLabelCode("pkg-1")).thenReturn(Optional.empty());

            assertThat(service.scan(load.id(), UUID.randomUUID(), "pkg-1", actor).loadedPackageCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("a label no parcel has is PACKAGE_NOT_FOUND")
        void unknownLabel() {
            when(packages.findByLabelCode(any())).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.scan(load.id(), UUID.randomUUID(), "PKG-9", actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("an LPN of a carton still at Carton Check reports its real status")
        void unlabeledLpn() {
            PackageJpaEntity carton = PackageJpaEntity.carton(UUID.randomUUID(), UUID.randomUUID(), 1,
                    "SO-1-C1", UUID.randomUUID(), "LPN-1");
            when(packages.findUnlabeledByLpn("LPN-1")).thenReturn(List.of(carton));

            var thrown = refusal(() -> service.scan(load.id(), UUID.randomUUID(), "LPN-1", actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.PACKAGE_NOT_READY);
            assertThat(thrown.details()).containsEntry("packageStatus", "TO_CHECK");
        }

        @Test
        @DisplayName("an LPN of an unlabeled carton in another warehouse stays unknown")
        void unlabeledLpnOutsideScope() {
            PackageJpaEntity carton = PackageJpaEntity.carton(UUID.randomUUID(), UUID.randomUUID(), 1,
                    "SO-1-C1", UUID.randomUUID(), "LPN-1");
            when(packages.findUnlabeledByLpn("LPN-1")).thenReturn(List.of(carton));
            when(picks.warehouseOfPack(carton.getPackId())).thenReturn(Optional.of(OTHER_WAREHOUSE));

            WithCurrentUser.run(FulfillmentFixtures.userOf(WAREHOUSE), DataScope.WAREHOUSE, () -> {
                var thrown = refusal(() -> service.scan(load.id(), UUID.randomUUID(), "LPN-1", actor));
                assertThat(thrown.errorCode()).isEqualTo(ErrorCode.PACKAGE_NOT_FOUND);
            });
        }

        @Test
        @DisplayName("a parcel already loaded on another load is PACKAGE_ALREADY_LOADED, naming it")
        void alreadyOnAnotherLoad() {
            UUID otherId = UUID.randomUUID();
            DispatchLoadPackageJpaEntity elsewhere = new DispatchLoadPackageJpaEntity(UUID.randomUUID(), otherId,
                    parcel.getId(), row.getId());
            when(loaded.findByPackageIdAndActiveTrue(parcel.getId())).thenReturn(Optional.of(elsewhere));
            DispatchLoadJpaEntity otherHeader = mock(DispatchLoadJpaEntity.class);
            when(otherHeader.getCode()).thenReturn("LD-OTHER");
            when(loads.findById(otherId)).thenReturn(Optional.of(otherHeader));

            var thrown = refusal(() -> service.scan(load.id(), UUID.randomUUID(), "PKG-1", actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.PACKAGE_ALREADY_LOADED);
            assertThat(thrown.getMessage()).contains("LD-OTHER");
            assertThat(thrown.details()).containsEntry("loadCode", "LD-OTHER")
                    .containsEntry("shipmentCode", row.getCode())
                    .containsEntry("shipmentStatus", "READY_TO_DISPATCH");
        }

        @Test
        @DisplayName("the same scan id on the same label answers as before; on another label or load it is LOAD_SCAN_ID_CONFLICT")
        void scanIdReplay() {
            UUID scanId = UUID.randomUUID();
            DispatchLoadPackageJpaEntity recorded = new DispatchLoadPackageJpaEntity(UUID.randomUUID(), load.id(),
                    parcel.getId(), row.getId());
            when(loaded.findByScanId(scanId)).thenReturn(Optional.of(recorded));
            when(packages.findById(parcel.getId())).thenReturn(Optional.of(parcel));

            assertThat(service.scan(load.id(), scanId, "pkg-1", actor).loadedPackageCount()).isZero();

            assertThat(refusal(() -> service.scan(load.id(), scanId, "PKG-2", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_SCAN_ID_CONFLICT);
        }

        @Test
        @DisplayName("a parcel can be taken off the vehicle again; not loaded, nothing changes")
        void unscans() {
            service.scan(load.id(), UUID.randomUUID(), "PKG-1", actor);

            assertThat(service.unscan(load.id(), parcel.getId(), actor).loadedPackageCount()).isZero();
            org.mockito.Mockito.clearInvocations(store);
            service.unscan(load.id(), parcel.getId(), actor);
            verify(store, never()).save(any(), any());
        }

        private PackageJpaEntity carton(int version, boolean legacy, PackageStatus status) {
            UUID staff = UUID.randomUUID();
            PackageJpaEntity carton = PackageJpaEntity.carton(UUID.randomUUID(), UUID.randomUUID(), 1, "SO-1-C1",
                    UUID.randomUUID(), "LPN-1");
            carton.applyCarton(status, null, null, version > 0 ? Instant.now() : null, version > 0 ? staff : null,
                    version, new BigDecimal("5"), new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("25"),
                    null, true, row.getId(), null, null, null, null, null, null, null, legacy);
            return carton;
        }

        private void cartonFound(PackageJpaEntity carton) {
            when(packages.findByLabelCode("SO-1-C1")).thenReturn(Optional.of(carton));
            when(packages.findLabeledByLpn("LPN-1")).thenReturn(List.of(carton));
        }

        @Test
        @DisplayName("loading takes the label's code: the latest version, or the code without a version (LC-Q5), loads the carton")
        void loadsByLabelCode() {
            PackageJpaEntity carton = carton(2, false, PackageStatus.LABELED);
            cartonFound(carton);
            when(shipments.findById(row.getId())).thenReturn(Optional.of(row));
            assertThat(service.scan(load.id(), UUID.randomUUID(), "SO-1-C1-V2", actor).loadedPackageCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("the LPN is refused (LOAD_SCAN_NEEDS_SHIPPING_LABEL), an old version is LABEL_VOIDED naming the current "
                + "one, a removed carton's label LABEL_CARTON_REMOVED, an old-style carton LABEL_REPRINT_NEEDED")
        void labelRules() {
            cartonFound(carton(2, false, PackageStatus.LABELED));
            assertThat(refusal(() -> service.scan(load.id(), UUID.randomUUID(), "LPN-1", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_SCAN_NEEDS_SHIPPING_LABEL);
            var voided = refusal(() -> service.scan(load.id(), UUID.randomUUID(), "SO-1-C1-V1", actor));
            assertThat(voided.errorCode()).isEqualTo(ErrorCode.LABEL_VOIDED);
            assertThat(voided.details()).containsEntry("currentVersion", 2);

            cartonFound(carton(1, false, PackageStatus.REMOVED));
            assertThat(refusal(() -> service.scan(load.id(), UUID.randomUUID(), "SO-1-C1-V1", actor)).errorCode())
                    .isEqualTo(ErrorCode.LABEL_CARTON_REMOVED);

            cartonFound(carton(1, true, PackageStatus.LABELED));
            assertThat(refusal(() -> service.scan(load.id(), UUID.randomUUID(), "LPN-1", actor)).errorCode())
                    .isEqualTo(ErrorCode.LABEL_REPRINT_NEEDED);
            assertThat(refusal(() -> service.scan(load.id(), UUID.randomUUID(), "SO-1-C1-V1", actor)).errorCode())
                    .isEqualTo(ErrorCode.LABEL_REPRINT_NEEDED);
        }
    }

    @Nested
    @DisplayName("a load of the parcel shipping that was removed (history)")
    class History {

        private DispatchLoad history(LoadStatus status) {
            boolean dispatched = status == LoadStatus.DISPATCHED;
            DispatchLoad old = DispatchLoad.restore(new DispatchLoad.Snapshot(UUID.randomUUID(), "LD-20261020-0001",
                    UUID.randomUUID(), WAREHOUSE, null, "51C-1", "An", null, status, NOW.minusSeconds(7200),
                    actor.userId(), dispatched ? NOW.minusSeconds(3600) : null, dispatched ? actor.userId() : null,
                    dispatched ? "Mr Hung" : null, null, null, dispatched ? null : NOW.minusSeconds(3600),
                    dispatched ? null : actor.userId(), dispatched ? null : "the driver did not come", 3, List.of(),
                    List.of()));
            DispatchLoadJpaEntity oldHeader = new DispatchLoadJpaEntity(old.snapshot());
            oldHeader.apply(old.snapshot());
            var key = mock(DispatchLoadJpaRepository.LoadKey.class);
            when(key.getWarehouseId()).thenReturn(WAREHOUSE);
            when(loads.findKeyById(old.id())).thenReturn(Optional.of(key));
            when(loads.lockById(old.id())).thenReturn(Optional.of(oldHeader));
            when(store.load(oldHeader)).thenReturn(old);
            return old;
        }

        @Test
        @DisplayName("dispatched, it answers as it is; cancelled, it is never handed over (INVALID_LOAD_TRANSITION); "
                + "nothing is told to any order")
        void neverHandedOverAgain() {
            DispatchLoad dispatched = history(LoadStatus.DISPATCHED);
            DispatchLoad cancelled = history(LoadStatus.CANCELLED);
            Dispatching.Handover signed = new Dispatching.Handover(3L, UUID.randomUUID(), List.of(), null);

            assertThat(service.handOver(dispatched.id(), signed, actor).status()).isEqualTo("DISPATCHED");
            assertThat(refusal(() -> service.handOver(cancelled.id(), signed, actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
            verify(planVehicles, never()).lock(any());
            verify(orders, never()).recordHandover(any(), any());
            verify(store, never()).save(any(), any());
        }
    }

    @Nested
    @DisplayName("a load plan's vehicle")
    class Vehicle {

        private DispatchLoad vehicle;
        private DispatchLoadJpaEntity vehicleHeader;

        @BeforeEach
        void aPlannedVehicle() {
            vehicle = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V1", UUID.randomUUID(), WAREHOUSE,
                    UUID.randomUUID());
            vehicleHeader = new DispatchLoadJpaEntity(vehicle.snapshot());
            vehicleHeader.apply(vehicle.snapshot());
            var key = mock(DispatchLoadJpaRepository.LoadKey.class);
            when(key.getWarehouseId()).thenReturn(WAREHOUSE);
            when(key.getLoadPlanVehicleId()).thenReturn(vehicle.loadPlanVehicleId());
            when(loads.findKeyById(vehicle.id())).thenReturn(Optional.of(key));
            when(loads.lockById(vehicle.id())).thenReturn(Optional.of(vehicleHeader));
            when(store.load(vehicleHeader)).thenReturn(vehicle);
        }

        private PlanVehicles.PlanOfLoad confirmedPlan() {
            var scenario = FulfillmentFixtures.confirmedPlanLeavingOneBehind();
            var ctx = new PlanVehicles.PlanOfLoad(new com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity(scenario.plan().snapshot()), scenario.plan(), scenario.plan().activeVehicles().getFirst());
            when(planVehicles.lock(vehicle.loadPlanVehicleId())).thenReturn(ctx);
            when(planVehicles.read(any())).thenReturn(ctx);
            return ctx;
        }

        @Test
        @DisplayName("a load that does not exist is LOAD_NOT_FOUND on every change")
        void unknownLoad() {
            UUID unknown = UUID.randomUUID();
            when(loads.findKeyById(unknown)).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.assign(unknown, new Dispatching.AssignmentRequest(UUID.randomUUID(),
                    UUID.randomUUID(), null, 0L), actor)).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
            assertThat(refusal(() -> service.startLoading(unknown, actor)).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
            assertThat(refusal(() -> service.unassign(unknown, new Dispatching.UnassignmentRequest("x", 0L), actor))
                    .errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        }

        private DispatchLoad.Crew crewChecked() {
            DispatchLoad.Crew crew = new DispatchLoad.Crew(UUID.randomUUID(), "51C-9", UUID.randomUUID(), "An",
                    "0912000001");
            when(assignments.requireEligible(eq(vehicleHeader), any(), eq(crew.vehicleId()), eq(crew.driverUserId())))
                    .thenReturn(crew);
            return crew;
        }

        @Test
        @DisplayName("XR-2: a confirmed plan's trip is assigned the crew the checks let through - plate, driver and "
                + "phone copied - and saved; the history is the store's to write")
        void assigns() {
            var ctx = confirmedPlan();
            DispatchLoad.Crew crew = crewChecked();

            var detail = service.assign(vehicle.id(), new Dispatching.AssignmentRequest(crew.vehicleId(),
                    crew.driverUserId(), " cổng 2 ", vehicleHeader.getVersion()), actor);

            assertThat(vehicle.status()).isEqualTo(LoadStatus.ASSIGNED);
            assertThat(detail.status()).isEqualTo("ASSIGNED");
            assertThat(detail.vehiclePlate()).isEqualTo("51C-9");
            assertThat(detail.driverName()).isEqualTo("An");
            assertThat(detail.assignment()).satisfies(a -> {
                assertThat(a.vehicleId()).isEqualTo(crew.vehicleId());
                assertThat(a.driverUserId()).isEqualTo(crew.driverUserId());
                assertThat(a.driverPhone()).isEqualTo("0912000001");
                assertThat(a.note()).isEqualTo("cổng 2");
                assertThat(a.assignedBy()).isEqualTo(actor.userId());
            });
            assertThat(detail.waybillNo()).as("no waybill number any more").isNull();
            verify(assignments).requireEligible(vehicleHeader, ctx.vehicle().spec().typeId(), crew.vehicleId(),
                    crew.driverUserId());
            verify(store).save(vehicle, vehicleHeader);
        }

        @Test
        @DisplayName("the trip changed since the dispatcher saw it: OPTIMISTIC_LOCK, nothing checked or saved")
        void assignAgainstAnOldVersion() {
            confirmedPlan();
            assertThat(refusal(() -> service.assign(vehicle.id(), new Dispatching.AssignmentRequest(UUID.randomUUID(),
                    UUID.randomUUID(), null, vehicleHeader.getVersion() + 1), actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(refusal(() -> service.unassign(vehicle.id(), new Dispatching.UnassignmentRequest("x", null),
                    actor)).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            verify(store, never()).save(any(), any());
        }

        @Test
        @DisplayName("a crew the checks refuse is refused, writing nothing (LOAD_VEHICLE_BUSY names the other trip)")
        void aBusyVehicleIsRefused() {
            confirmedPlan();
            UUID vehicleId = UUID.randomUUID();
            when(assignments.requireEligible(any(), any(), eq(vehicleId), any())).thenThrow(new BusinessException(
                    ErrorCode.LOAD_VEHICLE_BUSY, "Vehicle 51C-9 is on trip SFC-HCM-261022-002-7"));

            assertThat(refusal(() -> service.assign(vehicle.id(), new Dispatching.AssignmentRequest(vehicleId,
                    UUID.randomUUID(), null, vehicleHeader.getVersion()), actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_VEHICLE_BUSY);
            assertThat(vehicle.status()).isEqualTo(LoadStatus.PLANNED);
            verify(store, never()).save(any(), any());
        }

        @Test
        @DisplayName("a vehicle whose plan was reopened is not assigned: INVALID_LOAD_PLAN_TRANSITION")
        void planMustBeConfirmedToAssign() {
            var ctx = confirmedPlan();
            ctx.plan().reopen("again", false, actor.userId(), NOW);

            assertThat(refusal(() -> service.assign(vehicle.id(), new Dispatching.AssignmentRequest(UUID.randomUUID(),
                    UUID.randomUUID(), null, vehicleHeader.getVersion()), actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
        }

        @Test
        @DisplayName("loading cannot start on a trip that is not booked (none is any more): INVALID_LOAD_TRANSITION")
        void loadingNeedsABooking() {
            confirmedPlan();
            when(shipments.findByIdIn(any())).thenReturn(List.of());

            assertThat(refusal(() -> service.startLoading(vehicle.id(), actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_TRANSITION);
            verify(leftBehind, never()).splitOff(any(), any(), any());
        }

        @Test
        @DisplayName("an assigned trip is unassigned with a reason: PLANNED, the crew let go; without a reason "
                + "VALIDATION_FAILED")
        void unassigns() {
            confirmedPlan();
            DispatchLoad.Crew crew = crewChecked();
            service.assign(vehicle.id(), new Dispatching.AssignmentRequest(crew.vehicleId(), crew.driverUserId(), null,
                    vehicleHeader.getVersion()), actor);

            assertThat(refusal(() -> service.unassign(vehicle.id(), new Dispatching.UnassignmentRequest(" ",
                    vehicleHeader.getVersion()), actor)).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            var detail = service.unassign(vehicle.id(), new Dispatching.UnassignmentRequest("truck broke down",
                    vehicleHeader.getVersion()), actor);

            assertThat(vehicle.status()).isEqualTo(LoadStatus.PLANNED);
            assertThat(detail.assignment()).isNull();
            assertThat(detail.vehiclePlate()).isNull();
        }

        @Test
        @DisplayName("an unloaded parcel needs a label that exists: PACKAGE_NOT_FOUND")
        void unloadNeedsAKnownLabel() {
            confirmedPlan();
            when(packages.findByLabelCode(any())).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.unload(vehicle.id(), "PKG-X", actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("a parcel not on the list to unload is PACKAGE_NOT_IN_LOAD")
        void unloadOfAParcelNotToBeUnloaded() {
            confirmedPlan();
            PackageJpaEntity parcel = FulfillmentFixtures.parcel(UUID.randomUUID(), 1, "40", "30", "25", "5");
            when(packages.findByLabelCode("PKG-1")).thenReturn(Optional.of(parcel));

            assertThat(refusal(() -> service.unload(vehicle.id(), "PKG-1", actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKAGE_NOT_IN_LOAD);
        }
    }

    @Nested
    @DisplayName("the printable manifest (09 §3 Output)")
    class Manifest {

        @Test
        @DisplayName("a manifest that does not exist is LOAD_NOT_FOUND")
        void unknown() {
            assertThat(refusal(() -> service.manifest(UUID.randomUUID())).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        }

        @Test
        @DisplayName("lists each shipment with its recipient, parcels and weight")
        void printsTheManifest() {
            ShipmentJpaEntity row = shipmentRow();
            PackageJpaEntity parcel = parcelOf(row, 1);
            onManifest(row);
            when(packages.findByShipmentIdIn(any())).thenReturn(List.of(parcel));
            var address = new OrderSummary.AddressSummary(null, "0911", "12 Nguyen Hue", null, "W1", "Ben Nghe", "P1", "HCM",
                    "VN", "700000");
            OrderSummary base = orderWithShipment(row, true, 3);
            when(orders.findById(row.getOrderId())).thenReturn(Optional.of(new OrderSummary(row.getOrderId(), "SO-0042",
                    base.customerId(), OrderStatus.PACKED, base.total(), base.lines(), NOW, null, null, null, "Ms Lan", null,
                    "0900", address, null, WAREHOUSE, NOW, null, base.lifecycle())));

            var manifest = service.manifest(load.id());

            assertThat(manifest.loadCode()).isEqualTo(load.code());
            assertThat(manifest.warehouseName()).isEqualTo("HCM warehouse");
            assertThat(manifest.waybillNo()).isEqualTo(TripAssignments.LEGACY_WAYBILL);
            assertThat(manifest.packageCount()).isEqualTo(1);
            assertThat(manifest.totalWeightKg()).isEqualByComparingTo("5");
            assertThat(manifest.shipments()).singleElement().satisfies(line -> {
                assertThat(line.orderNumber()).isEqualTo("SO-0042");
                assertThat(line.recipientName()).isEqualTo("Ms Lan");
                assertThat(line.recipientPhone()).isEqualTo("0911");
                assertThat(line.deliveryAddress()).isEqualTo("12 Nguyen Hue, Ben Nghe, HCM");
            });
        }
    }
}
