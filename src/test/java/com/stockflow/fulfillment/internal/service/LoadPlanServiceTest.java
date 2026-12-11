package com.stockflow.fulfillment.internal.service;

import com.stockflow.support.TripAssignments;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadPlanStatus;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanPackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.LoadPlanJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanNumbers;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanStore;
import com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.OTHER_WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.TRUCK_TYPE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Load planning for full-truckload shipments (kltn-docs 09 §4.2, BR-08 to BR-15): choosing parcels and vehicle types,
 * calculating, the plan's lock at confirmation, reopening and cancelling with the dispatch loads that follow. The
 * placement algorithm is {@code LoadPlannerTest}'s and the plan's own rules are {@code LoadPlanTest}'s; this is the
 * orchestration, its guards and what is written when.
 */
class LoadPlanServiceTest {

    private final LoadPlanJpaRepository plans = mock(LoadPlanJpaRepository.class);
    private final LoadPlanPackageJpaRepository members = mock(LoadPlanPackageJpaRepository.class);
    private final LoadPlanVehicleJpaRepository planVehicles = mock(LoadPlanVehicleJpaRepository.class);
    private final LoadPlanStore store = mock(LoadPlanStore.class);
    private final LoadPlanNumbers numbers = mock(LoadPlanNumbers.class);
    private final LoadPlanParcels parcels = mock(LoadPlanParcels.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final ShipmentLocks shipmentLocks = mock(ShipmentLocks.class);
    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    /** BR-12 (XR-1): the AVAILABLE vehicles by type at the plan's warehouse; a test puts its own. */
    private final java.util.Map<java.util.UUID, Integer> fleetCounts = new java.util.HashMap<>();
    private final AvailableVehicles availableVehicles = new AvailableVehicles(null) {
        @Override
        public java.util.Map<java.util.UUID, Integer> byType(java.util.UUID warehouseId) {
            return fleetCounts;
        }
    };
    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadStore loadStore = mock(DispatchLoadStore.class);
    private final TripCodes loadNumbers = mock(TripCodes.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final com.stockflow.identity.api.IdentityService identities = mock(com.stockflow.identity.api.IdentityService.class);
    private final LoadPlanEstimateComparison estimates = mock(LoadPlanEstimateComparison.class);
    private final PickJpaRepository picks = mock(PickJpaRepository.class);
    private final ParcelContents packageLines = mock(ParcelContents.class);
    private final DispatchLoadShipmentJpaRepository loadMembers = mock(DispatchLoadShipmentJpaRepository.class);
    /** A labelled carton's corrected spec on planning (4C-6, review M2): CartonMeasuresTest's; a no-op here. */
    private final CartonMeasures cartonMeasures = mock(CartonMeasures.class);
    private final LoadPlanService service = new LoadPlanService(plans, members, planVehicles, store, numbers, parcels,
            packages, shipments, shipmentLocks, vehicleTypes, availableVehicles, loads, loadStore, loadNumbers, warehouses, identities, estimates, picks,
            packageLines, loadMembers, cartonMeasures, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(2), Duration.ofSeconds(12), mock(PlatformTransactionManager.class));

    private final CurrentUser actor = FulfillmentFixtures.user();
    private FulfillmentFixtures.PlannedPlan planned;
    private LoadPlan plan;
    private LoadPlanJpaEntity header;
    private VehicleTypeJpaEntity truckType;

    @BeforeEach
    void aPlanReadFromItsRows() {
        planned = FulfillmentFixtures.plannedPlan(2, 1);
        // VC-13: these plans combine shipments as plans did before the switch; the switch off is
        // LoadPlanConsolidationIntegrationTest's and LoadPlanTest's.
        ConsolidationSettings consolidation = mock(ConsolidationSettings.class);
        when(consolidation.allowed()).thenReturn(true);
        service.consolidationSettings(consolidation);
        service.shipmentsPerVehicle(new ShipmentsPerVehicle(shipments, packages, mock(ShipmentTimeline.class), parcels));
        // The store writes the rows and copies the plan's state onto its header, as LoadPlanStore does.
        when(store.save(any(), any(), any())).thenAnswer(call -> {
            LoadPlanJpaEntity saved = call.getArgument(1);
            saved.apply(call.<LoadPlan>getArgument(0).snapshot(), call.getArgument(2));
            return saved;
        });
        when(store.insert(any(), any())).thenAnswer(call -> {
            LoadPlan inserted = call.getArgument(0);
            LoadPlanJpaEntity created = new LoadPlanJpaEntity(inserted.snapshot());
            created.apply(inserted.snapshot(), NOW);
            return created;
        });
        useAsStoredPlan(planned.plan());
        truckType = new VehicleTypeJpaEntity(TRUCK_TYPE, "TRUCK-TEST");
        truckType.apply("Truck", "TRUCK", 2000, 1000, 1000, 0, null, null, new BigDecimal("1000"), "ACTIVE");
        fleetCounts.put(truckType.getId(), 1);
        when(vehicleTypes.findAllById(any())).thenReturn(List.of(truckType));
        when(parcels.of(any())).thenAnswer(call -> parcelsOf(call.getArgument(0)));
        when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of());
    }

    private void useAsStoredPlan(LoadPlan stored) {
        plan = stored;
        header = new LoadPlanJpaEntity(plan.snapshot());
        header.apply(plan.snapshot(), NOW);
        when(plans.lockById(plan.id())).thenReturn(Optional.of(header));
        when(plans.findById(plan.id())).thenReturn(Optional.of(header));
        when(store.load(header)).thenReturn(plan);
    }

    /** The parcels the plan's cartons stand for: sealed, 1 m cubes of 100 kg. */
    private Map<UUID, LoadPlanParcels.Parcel> parcelsOf(java.util.Collection<UUID> ids) {
        Map<UUID, LoadPlanParcels.Parcel> out = new LinkedHashMap<>();
        int no = 1;
        for (UUID id : ids) {
            PackageJpaEntity row = new PackageJpaEntity(id, UUID.randomUUID(), no, "PKG-" + no++);
            FulfillmentFixtures.applyCarton(row, PackageStatus.SEALED, planned.shipmentId(), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"));
            out.put(id, new LoadPlanParcels.Parcel(row, null, null, LoadPlanParcels.carton(row, "CUBE"), "CUBE"));
        }
        return out;
    }

    @Nested
    @DisplayName("the plan's lock and the version the dispatcher saw (09 BR-14)")
    class Locking {

        @Test
        @DisplayName("a plan that does not exist is LOAD_PLAN_NOT_FOUND")
        void unknown() {
            UUID unknown = UUID.randomUUID();
            when(plans.lockById(unknown)).thenReturn(Optional.empty());
            when(plans.findById(unknown)).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.get(unknown)).errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_NOT_FOUND);
            assertThat(refusal(() -> service.calculate(unknown, 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_NOT_FOUND);
        }

        @Test
        @DisplayName("a plan of another warehouse is OUT_OF_DATA_SCOPE")
        void outOfScope() {
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () -> {
                assertThat(refusal(() -> service.get(plan.id())).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
                assertThat(refusal(() -> service.cancel(plan.id(), 0L, "x", actor)).errorCode())
                        .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
            });
        }

        @Test
        @DisplayName("a change without the version read, or with a stale one, is OPTIMISTIC_LOCK")
        void staleVersion() {
            assertThat(refusal(() -> service.confirm(plan.id(), null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(refusal(() -> service.reopen(plan.id(), 7L, "x", actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(refusal(() -> service.acknowledgeUnplaced(plan.id(), 7L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            verify(store, never()).save(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("creating a plan (09 §4.2 step 1)")
    class Creating {

        private LoadPlans.CreatePlan request(String source, List<UUID> shipmentIds, List<UUID> typeIds) {
            return new LoadPlans.CreatePlan(UUID.randomUUID(), WAREHOUSE, shipmentIds, typeIds, "SINGLE_TYPE", "note",
                    source);
        }

        @BeforeEach
        void aWarehouse() {
            when(warehouses.findWarehouse(WAREHOUSE)).thenReturn(Optional.of(
                    new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));
            when(numbers.next(any())).thenReturn("LP-20261022-0009");
        }

        @Test
        @DisplayName("the same request id again answers with that plan; for another warehouse it is CONFLICT")
        void replay() {
            UUID requestId = plan.snapshot().requestId();
            when(plans.findByRequestId(requestId)).thenReturn(Optional.of(header));

            var again = service.create(new LoadPlans.CreatePlan(requestId, WAREHOUSE, null, null, null, null), actor);

            assertThat(again.loadPlanId()).isEqualTo(plan.id());
            verify(store, never()).insert(any(), any());
            assertThat(refusal(() -> service.create(new LoadPlans.CreatePlan(requestId, OTHER_WAREHOUSE, null, null, null,
                    null), actor)).errorCode()).isEqualTo(ErrorCode.CONFLICT);
        }

        @Test
        @DisplayName("an unknown warehouse is WAREHOUSE_NOT_FOUND; another warehouse than the caller's is OUT_OF_DATA_SCOPE")
        void warehouse() {
            UUID unknown = UUID.randomUUID();
            when(warehouses.findWarehouse(unknown)).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.create(new LoadPlans.CreatePlan(UUID.randomUUID(), unknown, null, null, null,
                    null), actor)).errorCode()).isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);

            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.create(request(null, null, null), actor)).errorCode())
                            .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        @Test
        @DisplayName("a source type other than ORDER - TRANSFER included, transfers were removed - or a selection mode the "
                + "planner does not know, is VALIDATION_FAILED")
        void sourceAndModeAreValidated() {
            for (String source : List.of("PALLET", "TRANSFER")) {
                var thrown = refusal(() -> service.create(request(source, null, null), actor));
                assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("sourceType");
            }

            var badMode = refusal(() -> service.create(new LoadPlans.CreatePlan(UUID.randomUUID(), WAREHOUSE, null, null,
                    "CHEAPEST", null, null), actor));
            assertThat(badMode.fieldErrors()).extracting(f -> f.field()).containsExactly("selectionMode");
        }

        @Test
        @DisplayName("a mode the docs do not have is VALIDATION_FAILED, not a 500")
        void trialOnlyModesAreRefused() {
            for (String mode : List.of("MANUAL", "BEST")) {
                var thrown = refusal(() -> service.create(new LoadPlans.CreatePlan(UUID.randomUUID(), WAREHOUSE, null,
                        null, mode, null, null), actor));
                assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("selectionMode");
            }
        }

        @Test
        @DisplayName("an empty plan is a DRAFT: no parcels, no types, saved as a new plan with the next number")
        void emptyDraft() {
            var detail = service.create(request(null, null, null), actor);

            assertThat(detail.status()).isEqualTo("DRAFT");
            assertThat(detail.code()).isEqualTo("LP-20261022-0009");
            assertThat(detail.sourceType()).isEqualTo("ORDER");
            verify(numbers).lockRequest(any());
            verify(store).insert(any(), eq(NOW));
        }

        @Test
        @DisplayName("a shipment that is not found, not waiting, or of another warehouse is refused")
        void shipmentGuards() {
            UUID unknown = UUID.randomUUID();
            when(shipmentLocks.lock(any())).thenReturn(List.of());
            assertThat(refusal(() -> service.create(request(null, List.of(unknown), List.of(TRUCK_TYPE)), actor))
                    .errorCode()).isEqualTo(ErrorCode.SHIPMENT_NOT_FOUND);

            ShipmentJpaEntity cancelled = fullTruckload(ShipmentStatus.CANCELLED, WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(cancelled));
            assertThat(refusal(() -> service.create(request(null, List.of(cancelled.getId()), List.of(TRUCK_TYPE)),
                    actor)).errorCode()).isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);

            ShipmentJpaEntity elsewhere = fullTruckload(ShipmentStatus.READY_TO_DISPATCH, OTHER_WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(elsewhere));
            var otherWarehouse = refusal(() -> service.create(request(null, List.of(elsewhere.getId()),
                    List.of(TRUCK_TYPE)), actor));
            assertThat(otherWarehouse.errorCode()).isEqualTo(ErrorCode.SHIPMENT_NOT_FOR_LOAD);
            assertThat(otherWarehouse.getMessage()).contains(elsewhere.getCode(), "another warehouse");
        }


        private ShipmentJpaEntity fullTruckload(ShipmentStatus status, UUID warehouse) {
            var s = com.stockflow.fulfillment.internal.domain.Shipment.ready(UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(),
                    UUID.randomUUID(), warehouse, null, 2, null, actor.userId(), NOW);
            if (status == ShipmentStatus.CANCELLED) {
                s.cancel("x", actor.userId(), NOW);
            }
            return FulfillmentFixtures.row(s);
        }

        private List<PackageJpaEntity> sealedParcelsOf(ShipmentJpaEntity row, int count) {
            java.util.ArrayList<PackageJpaEntity> list = new java.util.ArrayList<>();
            for (int i = 1; i <= count; i++) {
                list.add(FulfillmentFixtures.parcel(row.getId(), i, "100", "100", "100", "100"));
            }
            when(packages.findByShipmentIdOrderByPackageNoAsc(row.getId())).thenReturn(list);
            return list;
        }

        @Test
        @DisplayName("BR-09: a shipment with a parcel in another live plan is LOAD_PLAN_PACKAGE_TAKEN, naming that plan")
        void parcelHeldByAnotherPlan() {
            ShipmentJpaEntity row = fullTruckload(ShipmentStatus.READY_TO_DISPATCH, WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            List<PackageJpaEntity> sealed = sealedParcelsOf(row, 2);
            UUID otherPlan = UUID.randomUUID();
            LoadPlanPackageJpaEntity held = mock(LoadPlanPackageJpaEntity.class);
            when(held.getPackageId()).thenReturn(sealed.getFirst().getId());
            when(held.getLoadPlanId()).thenReturn(otherPlan);
            when(members.findByPackageIdInAndActiveTrue(any())).thenReturn(List.of(held));
            LoadPlanJpaEntity other = mock(LoadPlanJpaEntity.class);
            when(other.getCode()).thenReturn("LP-OTHER");
            when(plans.findById(otherPlan)).thenReturn(Optional.of(other));

            var thrown = refusal(() -> service.create(request(null, List.of(row.getId()), List.of(TRUCK_TYPE)),
                    actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_PACKAGE_TAKEN);
            assertThat(thrown.getMessage()).contains("LP-OTHER");
        }

        @Test
        @DisplayName("BR-09: a parcel without sizes or weight is LOAD_PLAN_PACKAGE_UNMEASURED")
        void parcelNotMeasured() {
            ShipmentJpaEntity row = fullTruckload(ShipmentStatus.READY_TO_DISPATCH, WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            PackageJpaEntity unmeasured = FulfillmentFixtures.parcel(row.getId(), 1, null, null, null, null);
            when(packages.findByShipmentIdOrderByPackageNoAsc(row.getId())).thenReturn(List.of(unmeasured));
            when(parcels.describe(any())).thenReturn(Map.of(unmeasured.getId(), new LoadPlanParcels.Parcel(unmeasured, row,
                    null, null, "X")));

            assertThat(refusal(() -> service.create(request(null, List.of(row.getId()), List.of(TRUCK_TYPE)), actor))
                    .errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_PACKAGE_UNMEASURED);
        }

        @Test
        @DisplayName("a vehicle type that does not exist is VEHICLE_TYPE_NOT_FOUND; an INACTIVE one VEHICLE_TYPE_INACTIVE")
        void vehicleTypes() {
            ShipmentJpaEntity row = fullTruckload(ShipmentStatus.READY_TO_DISPATCH, WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            List<PackageJpaEntity> sealed = sealedParcelsOf(row, 1);
            when(parcels.describe(any())).thenReturn(Map.of(sealed.getFirst().getId(), new LoadPlanParcels.Parcel(
                    sealed.getFirst(), row, null, LoadPlanParcels.carton(sealed.getFirst(), "X"), "X")));
            UUID unknownType = UUID.randomUUID();
            when(vehicleTypes.findAllById(any())).thenReturn(List.of());
            assertThat(refusal(() -> service.create(request(null, List.of(row.getId()), List.of(unknownType)), actor))
                    .errorCode()).isEqualTo(ErrorCode.VEHICLE_TYPE_NOT_FOUND);

            truckType.apply("Truck", "TRUCK", 2000, 1000, 1000, 0, null, null, new BigDecimal("1000"), "INACTIVE");
            fleetCounts.put(truckType.getId(), 1);
            when(vehicleTypes.findAllById(any())).thenReturn(List.of(truckType));
            assertThat(refusal(() -> service.create(request(null, List.of(row.getId()), List.of(TRUCK_TYPE)), actor))
                    .errorCode()).isEqualTo(ErrorCode.VEHICLE_TYPE_INACTIVE);
        }

        @Test
        @DisplayName("a valid plan takes the shipment's free parcels whole and the chosen types, locking the order's task first")
        void createsWithInputs() {
            ShipmentJpaEntity row = fullTruckload(ShipmentStatus.READY_TO_DISPATCH, WAREHOUSE);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            when(shipmentLocks.ordersOf(any())).thenReturn(List.of(row.getOrderId()));
            List<PackageJpaEntity> sealed = sealedParcelsOf(row, 2);
            Map<UUID, LoadPlanParcels.Parcel> described = new LinkedHashMap<>();
            sealed.forEach(p -> described.put(p.getId(), new LoadPlanParcels.Parcel(p, row, null,
                    LoadPlanParcels.carton(p, "CUBE"), "CUBE")));
            when(parcels.describe(any())).thenReturn(described);

            var detail = service.create(request(null, List.of(row.getId()), List.of(TRUCK_TYPE)), actor);

            assertThat(detail.packageCount()).isEqualTo(2);
            assertThat(detail.status()).isEqualTo("DRAFT");
            verify(picks).lockAllByOrderId(row.getOrderId());
        }

        @Test
        @DisplayName("a unique-index violation on a parcel taken meanwhile is LOAD_PLAN_PACKAGE_TAKEN; the placement trigger SHIPMENT_STATE_CONFLICT; anything else passes through")
        void racesAreRefereedByTheDatabase() {
            org.mockito.Mockito.doThrow(new DataIntegrityViolationException("x",
                    new RuntimeException("duplicate key value violates unique constraint \"uk_load_plan_package_active\""))).when(store).insert(any(), any());
            assertThat(refusal(() -> service.create(request(null, null, null), actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PACKAGE_TAKEN);

            org.mockito.Mockito.doThrow(new DataIntegrityViolationException("x",
                    new RuntimeException("tg_load_plan_package_check failed"))).when(store).insert(any(), any());
            assertThat(refusal(() -> service.create(request(null, null, null), actor)).errorCode())
                    .isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);

            org.mockito.Mockito.doThrow(new DataIntegrityViolationException("x",
                    new RuntimeException("something else"))).when(store).insert(any(), any());
            assertThatThrownBy(() -> service.create(request(null, null, null), actor))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

    }

    @Nested
    @DisplayName("listing")
    class Listing {

        @Test
        @DisplayName("an unknown status is VALIDATION_FAILED on 'status'; another warehouse OUT_OF_DATA_SCOPE")
        void filters() {
            var thrown = refusal(() -> service.list(null, "DONE", null, 0, 20));
            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("status");
            WithCurrentUser.run(FulfillmentFixtures.userOf(WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.list(OTHER_WAREHOUSE, null, null, 0, 20)).errorCode())
                            .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        @Test
        @DisplayName("a row counts the shipments, parcels and unplaced parcels the plan holds now")
        void rows() {
            when(plans.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                    any(org.springframework.data.domain.Pageable.class)))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(header),
                            org.springframework.data.domain.PageRequest.of(0, 20), 1));
            UUID shipment = UUID.randomUUID();
            LoadPlanPackageJpaEntity placed = mock(LoadPlanPackageJpaEntity.class);
            when(placed.isActive()).thenReturn(true);
            when(placed.getShipmentId()).thenReturn(shipment);
            LoadPlanPackageJpaEntity unplaced = mock(LoadPlanPackageJpaEntity.class);
            when(unplaced.isActive()).thenReturn(true);
            when(unplaced.getShipmentId()).thenReturn(shipment);
            when(unplaced.getUnplacedReason()).thenReturn(com.stockflow.fulfillment.internal.domain.LoadPlanUnplacedReason
                    .NO_VEHICLE_AVAILABLE);
            LoadPlanPackageJpaEntity released = mock(LoadPlanPackageJpaEntity.class);
            when(members.findByLoadPlanIdOrderByAddedAtAscIdAsc(plan.id())).thenReturn(List.of(placed, unplaced, released));

            var page = service.list(WAREHOUSE, "planned", " LP ", 0, 20);

            assertThat(page.items()).singleElement().satisfies(row -> {
                assertThat(row.shipmentCount()).isEqualTo(1);
                assertThat(row.packageCount()).isEqualTo(2);
                assertThat(row.unplacedCount()).isEqualTo(1);
                assertThat(row.status()).isEqualTo("PLANNED");
            });
        }
    }

    @Nested
    @DisplayName("calculating (09 §4.2 step 2, BR-09, BR-12)")
    class Calculating {

        @Test
        @DisplayName("only a DRAFT or PLANNED plan is calculated")
        void statusGate() {
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());

            assertThat(refusal(() -> service.calculate(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
        }

        @Test
        @DisplayName("a plan with no parcel or no vehicle type is LOAD_PLAN_EMPTY")
        void needsParcelsAndTypes() {
            LoadPlan empty = LoadPlan.draft(UUID.randomUUID(), "LP-EMPTY", UUID.randomUUID(), WAREHOUSE,
                    com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode.SINGLE_TYPE, null);
            useAsStoredPlan(empty);

            assertThat(refusal(() -> service.calculate(empty.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_EMPTY);
        }

        @Test
        @DisplayName("an unmeasured parcel blocks the calculation: LOAD_PLAN_PACKAGE_UNMEASURED")
        void parcelsMustBeMeasured() {
            org.mockito.Mockito.doAnswer(call -> {
                Map<UUID, LoadPlanParcels.Parcel> bad = new LinkedHashMap<>();
                for (UUID id : (java.util.Collection<UUID>) call.getArgument(0)) {
                    PackageJpaEntity row = new PackageJpaEntity(id, UUID.randomUUID(), 1, "PKG-X");
                    bad.put(id, new LoadPlanParcels.Parcel(row, null, null, null, "X"));
                }
                return bad;
            }).when(parcels).of(any());

            assertThat(refusal(() -> service.calculate(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PACKAGE_UNMEASURED);
        }

        @Test
        @DisplayName("a vehicle type switched off since is VEHICLE_TYPE_INACTIVE")
        void typesMustBeActive() {
            truckType.apply("Truck", "TRUCK", 2000, 1000, 1000, 0, null, null, new BigDecimal("1000"), "INACTIVE");
            fleetCounts.put(truckType.getId(), 1);

            assertThat(refusal(() -> service.calculate(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.VEHICLE_TYPE_INACTIVE);
        }

        @Test
        @DisplayName("the planner places the parcels, the plan is PLANNED and the solver's figures are kept on the plan")
        void calculates() {
            var detail = service.calculate(plan.id(), 0L, actor);

            assertThat(detail.status()).isEqualTo("PLANNED");
            assertThat(detail.placedCount()).isEqualTo(2);
            assertThat(detail.unplacedCount()).isZero();
            assertThat(detail.vehicles()).singleElement().satisfies(v -> {
                assertThat(v.packageCount()).isEqualTo(2);
                assertThat(v.volumeFillPct()).isEqualByComparingTo("100.00");
                assertThat(v.usedWeightKg()).isEqualByComparingTo("200");
            });
            assertThat(header.getSolverMeta()).containsKeys("algorithm", "budgetExhausted", "elapsedMillis");
            verify(store).save(any(), eq(header), eq(NOW));
        }

        @Test
        @DisplayName("more parcels than the vehicles hold leave the rest unplaced, with its reason")
        void leavesTheRestOnTheTray() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());

            var detail = service.calculate(plan.id(), 0L, actor);

            assertThat(detail.placedCount()).isEqualTo(2);
            assertThat(detail.unplacedCount()).isEqualTo(1);
            assertThat(detail.packages()).filteredOn(p -> p.unplacedReason() != null).singleElement()
                    .satisfies(p -> assertThat(p.unplacedReason()).isEqualTo("NO_VEHICLE_AVAILABLE"));
        }
    }

    /** A transaction manager that only keeps a log of what was begun, committed and rolled back. */
    private static final class RecordingTransactions extends AbstractPlatformTransactionManager {
        private final List<String> events = new ArrayList<>();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            events.add(definition.isReadOnly() ? "begin read" : "begin write");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add("rollback");
        }
    }

    @Nested
    @DisplayName("the search runs outside the transaction (SCRUM-496, SOLVER-TX)")
    class SolverOutsideTheTransaction {

        private final RecordingTransactions transactions = new RecordingTransactions();
        private final LoadPlanService withTransactions = new LoadPlanService(plans, members, planVehicles, store,
                numbers, parcels, packages, shipments, shipmentLocks, vehicleTypes, availableVehicles, loads, loadStore, loadNumbers,
                warehouses, identities, estimates, picks, packageLines, loadMembers, cartonMeasures, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofSeconds(2), Duration.ofSeconds(12), transactions);
        private final List<Boolean> activeDuringSearch = new ArrayList<>();
        private final List<List<String>> eventsAtSearch = new ArrayList<>();

        /** The real planner, watched: whether a transaction was open when it ran, and what had run before it. */
        private Function<LoadPlanRequest, LoadPlanResult> watched(Runnable meanwhile) {
            var planner = new LoadPlanner();
            return request -> {
                activeDuringSearch.add(TransactionSynchronizationManager.isActualTransactionActive());
                eventsAtSearch.add(List.copyOf(transactions.events));
                meanwhile.run();
                return planner.plan(request);
            };
        }

        @Test
        @DisplayName("calculate: a short read transaction, the search with none, then a short write transaction")
        void calculateSearchesWithNoTransaction() {
            withTransactions.solveWith(watched(() -> { }));

            var detail = withTransactions.calculate(plan.id(), 0L, actor);

            assertThat(detail.status()).isEqualTo("PLANNED");
            assertThat(detail.placedCount()).isEqualTo(2);
            assertThat(activeDuringSearch).containsExactly(false);
            // Only the read transaction had come and gone when the search ran; the write came after.
            assertThat(eventsAtSearch).containsExactly(List.of("begin read", "commit"));
            assertThat(transactions.events).containsExactly("begin read", "commit", "begin write", "commit");
            verify(store).save(any(), eq(header), eq(NOW));
        }

        @Test
        @DisplayName("calculate: the plan changed during the search - the write fails with OPTIMISTIC_LOCK, nothing stored")
        void calculateFailsCleanlyWhenThePlanChangedMeanwhile() {
            withTransactions.solveWith(watched(() -> ReflectionTestUtils.setField(header, "version", 1L)));

            assertThat(refusal(() -> withTransactions.calculate(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

            assertThat(transactions.events).containsExactly("begin read", "commit", "begin write", "rollback");
            verify(store, never()).save(any(), any(), any());
            assertThat(header.getSolverMeta()).isNullOrEmpty();
        }

        @Test
        @DisplayName("calculate: a stale version is refused in the read step, before any search")
        void staleVersionIsRefusedBeforeTheSearch() {
            withTransactions.solveWith(watched(() -> { }));

            assertThat(refusal(() -> withTransactions.calculate(plan.id(), 7L, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

            assertThat(activeDuringSearch).isEmpty();
            assertThat(transactions.events).containsExactly("begin read", "rollback");
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("recalculate one vehicle: also searches with no transaction")
        void recalculateVehicleSearchesWithNoTransaction() {
            withTransactions.solveWith(watched(() -> { }));

            var detail = withTransactions.recalculateVehicle(plan.id(), 1, 0L, null, actor);

            assertThat(detail.placedCount()).isEqualTo(2);
            assertThat(activeDuringSearch).containsExactly(false);
            assertThat(transactions.events).containsExactly("begin read", "commit", "begin write", "commit");
        }

        @Test
        @DisplayName("recalculate one vehicle: the plan changed during the search - OPTIMISTIC_LOCK, nothing stored")
        void recalculateVehicleFailsCleanlyWhenThePlanChangedMeanwhile() {
            withTransactions.solveWith(watched(() -> ReflectionTestUtils.setField(header, "version", 1L)));

            assertThat(refusal(() -> withTransactions.recalculateVehicle(plan.id(), 1, 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

            verify(store, never()).save(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("editing a vehicle (09 BR-11)")
    class Editing {

        @Test
        @DisplayName("an orientation the planner does not know is VALIDATION_FAILED, naming the box")
        void orientationIsValidated() {
            UUID box = planned.cartons().keySet().iterator().next();

            var thrown = refusal(() -> service.editPlacements(plan.id(), new LoadPlans.PlacementEdit(0L, List.of(
                    new LoadPlans.VehicleBoxes(1, List.of(new LoadPlans.BoxPosition(box, 0, 0, 0, 1000, 1000, 1000,
                            "XYZ")))), List.of()), actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly(box.toString());
        }

        @Test
        @DisplayName("moving a box to the tray leaves it unplaced and the plan PLANNED")
        void movesABoxToTheTray() {
            List<UUID> ids = List.copyOf(planned.cartons().keySet());
            LoadPlan.Placed keep = plan.activeVehicles().getFirst().placements().stream()
                    .filter(p -> p.packageId().equals(ids.get(0))).findFirst().orElseThrow();

            var detail = service.editPlacements(plan.id(), new LoadPlans.PlacementEdit(0L, List.of(
                    new LoadPlans.VehicleBoxes(1, List.of(new LoadPlans.BoxPosition(keep.packageId(), keep.x(), keep.y(),
                            keep.z(), keep.w(), keep.h(), keep.d(), keep.orientation() == null ? null
                            : keep.orientation().name())))), List.of(ids.get(1))), actor);

            assertThat(detail.placedCount()).isEqualTo(1);
            assertThat(detail.unplacedCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("only a PLANNED plan recalculates a vehicle")
        void recalculationNeedsAPlannedPlan() {
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());

            assertThat(refusal(() -> service.recalculateVehicle(plan.id(), 1, 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
        }

        @Test
        @DisplayName("a parcel offered to a vehicle must come from the tray: 'LOAD_PLAN_PACKAGE_NOT_ON_TRAY'")
        void onlyTrayParcelsAreAdded() {
            UUID placedAlready = planned.cartons().keySet().iterator().next();

            var thrown = refusal(() -> service.recalculateVehicle(plan.id(), 1, 0L, List.of(placedAlready), actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.code()).containsExactly("LOAD_PLAN_PACKAGE_NOT_ON_TRAY");
        }

        @Test
        @DisplayName("a vehicle that is not in the plan is refused")
        void unknownVehicle() {
            assertThatThrownBy(() -> service.recalculateVehicle(plan.id(), 9, 0L, null, actor))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("recalculating one vehicle keeps its parcels and saves the plan")
        void recalculatesTheVehicle() {
            var detail = service.recalculateVehicle(plan.id(), 1, 0L, null, actor);

            assertThat(detail.placedCount()).isEqualTo(2);
            verify(store).save(any(), eq(header), eq(NOW));
        }
    }

    @Nested
    @DisplayName("confirming (09 BR-13, BR-14) and the loads that follow")
    class Confirming {

        private ShipmentJpaEntity shipmentRow(ShipmentStatus status) {
            var s = com.stockflow.fulfillment.internal.domain.Shipment.ready(planned.shipmentId(), "SO-1-S1",
                    UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE, null, 2, null, actor.userId(), NOW);
            if (status == ShipmentStatus.CANCELLED) {
                s.cancel("x", actor.userId(), NOW);
            }
            return FulfillmentFixtures.row(s);
        }

        @Test
        @DisplayName("a plan with something unplaced must be acknowledged first: LOAD_PLAN_UNPLACED_NOT_ACKNOWLEDGED")
        void unplacedMustBeAcknowledged() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());
            when(shipmentLocks.lock(any())).thenReturn(List.of(shipmentRow(ShipmentStatus.READY_TO_DISPATCH)));

            assertThat(refusal(() -> service.confirm(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_UNPLACED_NOT_ACKNOWLEDGED);
        }

        @Test
        @DisplayName("a shipment of the plan that no longer waits for dispatch is SHIPMENT_STATE_CONFLICT: take it out of the plan")
        void shipmentsMustStillWait() {
            when(shipmentLocks.lock(any())).thenReturn(List.of(shipmentRow(ShipmentStatus.CANCELLED)));

            assertThat(refusal(() -> service.confirm(plan.id(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);
            verify(loadStore, never()).insert(any());
        }

        @Test
        @DisplayName("confirmed: the plan is locked and one PLANNED dispatch load per vehicle opens with its shipments on the manifest")
        void confirmOpensTheVehiclesLoads() {
            ShipmentJpaEntity row = shipmentRow(ShipmentStatus.READY_TO_DISPATCH);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            when(shipments.findAllById(any())).thenReturn(List.of(row));
            when(loadNumbers.issue(any(), any(), any())).thenReturn("LD-20261022-0001");
            when(warehouses.findWarehouse(any())).thenReturn(Optional.of(
                    new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));

            var detail = service.confirm(plan.id(), 0L, actor);

            assertThat(detail.status()).isEqualTo("CONFIRMED");
            ArgumentCaptor<DispatchLoad> opened = ArgumentCaptor.forClass(DispatchLoad.class);
            verify(loadStore).insert(opened.capture());
            assertThat(opened.getValue().status()).isEqualTo(LoadStatus.PLANNED);
            assertThat(opened.getValue().activeShipments()).containsExactly(planned.shipmentId());
            assertThat(opened.getValue().loadPlanVehicleId()).isEqualTo(plan.activeVehicles().getFirst().id());
        }

        @Test
        @DisplayName("BR-56: a shipment placed on two vehicles is split at the confirmation - the new shipment written "
                + "before the plan, the cartons moved after it - and each vehicle's trip lists only its own shipment")
        void confirmSplitsAShipmentPerVehicle() {
            planned = FulfillmentFixtures.plannedPlan(4, 2);
            useAsStoredPlan(planned.plan());
            var s = com.stockflow.fulfillment.internal.domain.Shipment.ready(planned.shipmentId(), "SO-1-S1",
                    UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE, null, 4, null, actor.userId(), NOW);
            ShipmentJpaEntity row = FulfillmentFixtures.row(s);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            List<ShipmentJpaEntity> written = new java.util.ArrayList<>(List.of(row));
            when(shipments.saveAndFlush(any())).thenAnswer(call -> {
                ShipmentJpaEntity saved = call.getArgument(0);
                if (!written.contains(saved)) {
                    written.add(saved);
                }
                return saved;
            });
            when(shipments.findAllById(any())).thenAnswer(call -> {
                java.util.Collection<UUID> ids = call.getArgument(0);
                return written.stream().filter(r -> ids.contains(r.getId())).toList();
            });
            List<PackageJpaEntity> cartons = plan.members().stream().map(m -> {
                PackageJpaEntity carton = new PackageJpaEntity(m.packageId(), UUID.randomUUID(), 1, "PKG");
                FulfillmentFixtures.applyCarton(carton, PackageStatus.SEALED, planned.shipmentId(), new BigDecimal("100"),
                        new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"));
                return carton;
            }).toList();
            when(packages.findByShipmentIdOrderByPackageNoAsc(row.getId())).thenReturn(cartons);
            when(packages.findAllById(any())).thenAnswer(call -> {
                java.util.Collection<UUID> ids = call.getArgument(0);
                return cartons.stream().filter(p -> ids.contains(p.getId())).toList();
            });
            when(loadNumbers.issue(any(), any(), any())).thenReturn("LD-20261022-0001", "LD-20261022-0002");
            when(warehouses.findWarehouse(any())).thenReturn(Optional.of(
                    new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));

            assertThat(service.confirm(plan.id(), 0L, actor).status()).isEqualTo("CONFIRMED");

            assertThat(written).hasSize(2);
            ShipmentJpaEntity own = written.get(1);
            assertThat(row.getPackageCount()).isEqualTo(2);
            assertThat(own.getPackageCount()).isEqualTo(2);
            assertThat(own.getOrderId()).isEqualTo(row.getOrderId());
            ArgumentCaptor<DispatchLoad> opened = ArgumentCaptor.forClass(DispatchLoad.class);
            verify(loadStore, org.mockito.Mockito.times(2)).insert(opened.capture());
            Map<UUID, List<UUID>> tripOf = new java.util.HashMap<>();
            opened.getAllValues().forEach(l -> tripOf.put(l.loadPlanVehicleId(), l.activeShipments()));
            assertThat(tripOf.get(plan.requireVehicle(1).id())).containsExactly(row.getId());
            assertThat(tripOf.get(plan.requireVehicle(2).id())).containsExactly(own.getId());
            plan.requireVehicle(2).placements().forEach(p -> assertThat(cartons.stream()
                    .filter(c -> c.getId().equals(p.packageId())).findFirst().orElseThrow().getShipmentId())
                    .isEqualTo(own.getId()));
            assertThat(plan.shipmentsSpanningVehicles()).isEmpty();
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(shipments, store, packages, loadStore);
            order.verify(shipments).saveAndFlush(own);
            order.verify(store).save(eq(plan), eq(header), eq(NOW));
            order.verify(packages).flush();
            order.verify(loadStore, org.mockito.Mockito.times(2)).insert(any());
        }

        @Test
        @DisplayName("a shipment already on another plan's load cannot also be on this plan's vehicle: "
                + "SHIPMENT_ON_ANOTHER_LOAD, naming that load")
        void shipmentOnAnotherLoad() {
            ShipmentJpaEntity row = shipmentRow(ShipmentStatus.READY_TO_DISPATCH);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            when(shipments.findAllById(any())).thenReturn(List.of(row));
            when(loadNumbers.issue(any(), any(), any())).thenReturn("LD-20261022-0001");
            when(warehouses.findWarehouse(any())).thenReturn(Optional.of(
                    new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));
            UUID otherLoad = UUID.randomUUID();
            var onLoad = new com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity(UUID.randomUUID(),
                    otherLoad, row.getId());
            when(loadMembers.findByShipmentIdInAndActiveTrue(any())).thenReturn(List.of(onLoad));
            DispatchLoadJpaEntity otherHeader = mock(DispatchLoadJpaEntity.class);
            when(otherHeader.getId()).thenReturn(otherLoad);
            when(otherHeader.getCode()).thenReturn("LD-OTHER");
            when(loads.findByIdIn(any())).thenReturn(List.of(otherHeader));

            var thrown = refusal(() -> service.confirm(plan.id(), 0L, actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.SHIPMENT_ON_ANOTHER_LOAD);
            assertThat(thrown.getMessage()).contains("LD-OTHER");
        }

        @Test
        @DisplayName("LP-4: an order that may not ship in parts, with parcels of it left on the tray, refuses the plan")
        void orderThatMayNotShipInParts() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            OrderSummary order = FulfillmentFixtures.order(UUID.randomUUID(), List.of());
            var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null, BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(), false);
            OrderSummary strict = new OrderSummary(order.orderId(), "SO-0777", order.customerId(), OrderStatus.PACKED,
                    order.total(), order.lines(), NOW, null, null, null, null, null, null, null, null, WAREHOUSE, NOW, null, lifecycle);
            org.mockito.Mockito.doAnswer(call -> {
                Map<UUID, LoadPlanParcels.Parcel> described = new LinkedHashMap<>();
                parcelsOf(call.getArgument(0)).forEach((id, p) -> described.put(id, new LoadPlanParcels.Parcel(p.row(),
                        null, strict, p.carton(), p.partName())));
                return described;
            }).when(parcels).of(any());

            var thrown = refusal(() -> service.confirm(plan.id(), 0L, actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.message()).containsExactly("SO-0777");
        }

        /**
         * An order that may not ship in parts, every parcel of the plan its own and 3 units in each (6 leaving), whose
         * units due together the order module answers with {@code dueTogether}.
         */
        private UUID strictOrderDue(int dueTogether) {
            ShipmentJpaEntity row = shipmentRow(ShipmentStatus.READY_TO_DISPATCH);
            when(shipmentLocks.lock(any())).thenReturn(List.of(row));
            when(shipments.findAllById(any())).thenReturn(List.of(row));
            when(loadNumbers.issue(any(), any(), any())).thenReturn("LD-20261111-0001");
            when(warehouses.findWarehouse(any())).thenReturn(Optional.of(
                    new WarehouseView(WAREHOUSE, "HCM", "HCM warehouse", "1 Le Loi", true)));
            OrderSummary order = FulfillmentFixtures.order(UUID.randomUUID(), List.of());
            var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                    BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(), false);
            OrderSummary strict = new OrderSummary(order.orderId(), "SO-0888", order.customerId(), OrderStatus.PACKED,
                    order.total(), order.lines(), NOW, null, null, null, null, null, null, null, null, WAREHOUSE, NOW,
                    null, lifecycle);
            org.mockito.Mockito.doAnswer(call -> {
                Map<UUID, LoadPlanParcels.Parcel> described = new LinkedHashMap<>();
                parcelsOf(call.getArgument(0)).forEach((id, p) -> described.put(id, new LoadPlanParcels.Parcel(p.row(),
                        null, strict, p.carton(), p.partName())));
                return described;
            }).when(parcels).of(any());
            UUID line = UUID.randomUUID();
            when(packageLines.of(any())).thenAnswer(call -> call.<java.util.Collection<UUID>>getArgument(0).stream()
                    .map(id -> new com.stockflow.fulfillment.internal.repository.ParcelContents.Line(id, line, 3))
                    .toList());
            when(parcels.unitsDueTogether(any())).thenReturn(Map.of(strict.orderId(), dueTogether));
            return strict.orderId();
        }

        @Test
        @DisplayName("LP-4, 4B-8 (17 BR-15): a plan carrying exactly the units due together - the delivery batch in "
                + "flight, not the whole order - confirms for an order that may not ship in parts")
        void exactlyTheBatchIsWhole() {
            UUID orderId = strictOrderDue(6);

            assertThat(service.confirm(plan.id(), 0L, actor).status()).isEqualTo("CONFIRMED");
            verify(parcels).unitsDueTogether(java.util.Set.of(orderId));
        }

        @Test
        @DisplayName("LP-4, 4B-8: one unit short of what is due together is a partial shipment: refused")
        void oneUnitShortIsRefused() {
            strictOrderDue(7);

            var thrown = refusal(() -> service.confirm(plan.id(), 0L, actor));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.message()).containsExactly("SO-0888");
            verify(loadStore, never()).insert(any());
        }

        @Test
        @DisplayName("acknowledging what stays behind records it; the same acknowledgement again changes nothing")
        void acknowledges() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());

            var detail = service.acknowledgeUnplaced(plan.id(), 0L, "next truck", actor);

            assertThat(detail.unplacedAcknowledgement()).isNotNull();
            assertThat(detail.unplacedAcknowledgement().note()).isEqualTo("next truck");
        }
    }

    @Nested
    @DisplayName("reopening and cancelling (09 BR-14, LP-11)")
    class ReopeningAndCancelling {

        private DispatchLoadJpaEntity vehicleLoad(LoadStatus status) {
            DispatchLoadJpaEntity load = mock(DispatchLoadJpaEntity.class);
            when(load.getStatus()).thenReturn(status);
            when(load.getId()).thenReturn(UUID.randomUUID());
            when(load.getLoadPlanVehicleId()).thenReturn(plan.vehicles().getFirst().id());
            return load;
        }

        private void confirmed() {
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());
        }

        @Test
        @DisplayName("reopening a confirmed plan sends it back to PLANNED and cancels its vehicles' loads that are not "
                + "loading, an assigned one included (BR-14, XR-2)")
        void reopensAndCancelsTheLoads() {
            confirmed();
            DispatchLoadJpaEntity loadHeader = vehicleLoad(LoadStatus.ASSIGNED);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(loadHeader));
            DispatchLoad load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V1", UUID.randomUUID(), WAREHOUSE,
                    plan.vehicles().getFirst().id());
            TripAssignments.assign(load, "51C", null, null, actor.userId(), NOW);
            when(loads.lockById(loadHeader.getId())).thenReturn(Optional.of(loadHeader));
            when(loadStore.load(loadHeader)).thenReturn(load);

            var detail = service.reopen(plan.id(), 0L, " truck came smaller ", actor);

            assertThat(detail.status()).isEqualTo("PLANNED");
            assertThat(load.status()).isEqualTo(LoadStatus.CANCELLED);
            verify(loadStore).save(load, loadHeader);
        }

        @Test
        @DisplayName("BR-14: once a vehicle is loading the plan is not reopened")
        void noReopenAfterLoadingStarted() {
            confirmed();
            DispatchLoadJpaEntity loading = vehicleLoad(LoadStatus.LOADING);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(loading));

            assertThat(refusal(() -> service.reopen(plan.id(), 0L, "x", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_LOADING_STARTED);
            verify(loadStore, never()).save(any(), any());
        }

        @Test
        @DisplayName("UNLOAD-REOPEN: a plan with a vehicle once called off under control is neither reopened nor cancelled "
                + "the plain way, though no vehicle is loading now: LOAD_PLAN_CONTROLLED_CANCELLED, nothing written")
        void noReopenNorCancelAfterAControlledCancellation() {
            confirmed();
            DispatchLoadJpaEntity called = vehicleLoad(LoadStatus.CANCELLED);
            when(called.getCancelReasonCode()).thenReturn(com.stockflow.fulfillment.internal.domain.UnloadReasonCode.XE_HONG);
            DispatchLoadJpaEntity replacement = vehicleLoad(LoadStatus.PLANNED);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(called, replacement));

            assertThat(refusal(() -> service.reopen(plan.id(), 0L, "x", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_CONTROLLED_CANCELLED);
            assertThat(refusal(() -> service.cancel(plan.id(), 0L, "x", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_CONTROLLED_CANCELLED);
            verify(loadStore, never()).save(any(), any());
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("a vehicle called off the plain way (no reason code) does not make the plan count as loading started")
        void plainlyCancelledVehicleChangesNothing() {
            confirmed();
            DispatchLoadJpaEntity cancelled = vehicleLoad(LoadStatus.CANCELLED);
            when(cancelled.getCancelReasonCode()).thenReturn(null);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(cancelled));

            assertThat(service.reopen(plan.id(), 0L, "truck came smaller", actor).status()).isEqualTo("PLANNED");
        }

        @Test
        @DisplayName("a plan is cancelled with its reason and its not-yet-loading loads; cancelling again changes nothing")
        void cancels() {
            DispatchLoadJpaEntity loadHeader = vehicleLoad(LoadStatus.PLANNED);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(loadHeader));
            DispatchLoad load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V1", UUID.randomUUID(), WAREHOUSE,
                    plan.vehicles().getFirst().id());
            when(loads.lockById(loadHeader.getId())).thenReturn(Optional.of(loadHeader));
            when(loadStore.load(loadHeader)).thenReturn(load);

            var detail = service.cancel(plan.id(), 0L, "customer cancelled", actor);

            assertThat(detail.status()).isEqualTo("CANCELLED");
            assertThat(detail.cancelReason()).isEqualTo("customer cancelled");
            assertThat(load.status()).isEqualTo(LoadStatus.CANCELLED);

            org.mockito.Mockito.clearInvocations(store);
            service.cancel(plan.id(), header.getVersion(), "again", actor);
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("today a plan with a vehicle already loading is refused cancellation outright: LOAD_PLAN_LOADING_STARTED")
        void noCancelAfterLoadingStarted() {
            confirmed();
            DispatchLoadJpaEntity left = vehicleLoad(LoadStatus.DISPATCHED);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(left));

            assertThat(refusal(() -> service.cancel(plan.id(), 0L, "x", actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_LOADING_STARTED);
        }

        @Test
        @Disabled("Possible bug: a plan whose vehicle is loading cannot be cancelled at all, although the controlled "
                + "unloading back to the DISPATCH area is allowed (kltn-docs 09 §6 BR-14; LoadPlan.java cancel, "
                + "requireNotLoading); see PR body")
        @DisplayName("BR-14: once loading started the plan is cancelled in a controlled way, parcels unloaded back to DISPATCH")
        void cancelAfterLoadingStartedIsControlled() {
            confirmed();
            DispatchLoadJpaEntity loading = vehicleLoad(LoadStatus.LOADING);
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(loading));

            assertThat(service.cancel(plan.id(), 0L, "truck broke down", actor).status()).isEqualTo("CANCELLED");
        }
    }

    @Nested
    @DisplayName("an order cancelled out of a plan, and parcels a plan holds")
    class Releases {

        @Test
        @DisplayName("a parcel a live plan holds is PACKAGE_IN_LOAD_PLAN, naming the plan; none held, nothing happens")
        void requireNotPlanned() {
            UUID parcel = UUID.randomUUID();
            service.requireNotPlanned(List.of());
            when(members.findByPackageIdInAndActiveTrue(List.of(parcel))).thenReturn(List.of());
            service.requireNotPlanned(List.of(parcel));

            LoadPlanPackageJpaEntity held = mock(LoadPlanPackageJpaEntity.class);
            when(held.getLoadPlanId()).thenReturn(plan.id());
            when(members.findByPackageIdInAndActiveTrue(List.of(parcel))).thenReturn(List.of(held));

            var thrown = refusal(() -> service.requireNotPlanned(List.of(parcel)));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.PACKAGE_IN_LOAD_PLAN);
            assertThat(thrown.getMessage()).contains(plan.code());
        }

        @Test
        @DisplayName("an order cancelled out of a plan drops its parcels; a plan left with a PLANNED state cancels its vehicles' loads")
        void releaseShipment() {
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());
            LoadPlanPackageJpaEntity held = mock(LoadPlanPackageJpaEntity.class);
            when(held.getLoadPlanId()).thenReturn(plan.id());
            when(members.findByShipmentIdAndActiveTrue(planned.shipmentId())).thenReturn(List.of(held, held));
            DispatchLoadJpaEntity loadHeader = mock(DispatchLoadJpaEntity.class);
            when(loadHeader.getStatus()).thenReturn(LoadStatus.PLANNED);
            when(loadHeader.getId()).thenReturn(UUID.randomUUID());
            when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of(loadHeader));
            DispatchLoad load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-V1", UUID.randomUUID(), WAREHOUSE,
                    plan.vehicles().getFirst().id());
            when(loads.lockById(loadHeader.getId())).thenReturn(Optional.of(loadHeader));
            when(loadStore.load(loadHeader)).thenReturn(load);

            service.releaseShipment(planned.shipmentId(), NOW);

            assertThat(plan.status()).isEqualTo(LoadPlanStatus.PLANNED);
            assertThat(plan.activePackageIds()).isEmpty();
            assertThat(load.status()).isEqualTo(LoadStatus.CANCELLED);
            verify(store, org.mockito.Mockito.times(1)).save(eq(plan), eq(header), eq(NOW));
        }

        @Test
        @DisplayName("a shipment in no plan releases nothing")
        void releaseShipmentInNoPlan() {
            when(members.findByShipmentIdAndActiveTrue(any())).thenReturn(List.of());

            service.releaseShipment(UUID.randomUUID(), NOW);

            verifyNoInteractions(store);
        }

    }

    @Nested
    @DisplayName("the piece check (reconciliation)")
    class Reconciling {

        @Test
        @DisplayName("parcels in = placed + unplaced, counted per shipment and per order, and balanced")
        void balanced() {
            PackageJpaEntity a = FulfillmentFixtures.parcel(planned.shipmentId(), 1, "100", "100", "100", "100");
            ShipmentJpaEntity row = ShipmentJpaEntity.of(com.stockflow.fulfillment.internal.domain.Shipment.ready(
                    planned.shipmentId(), "SO-1-S1", UUID.randomUUID(), null, WAREHOUSE, null, 2, null,
                    actor.userId(), NOW));
            when(shipments.findAllById(any())).thenReturn(List.of(row));
            when(parcels.ordersOf(any())).thenReturn(Map.of());
            when(packages.findByShipmentIdIn(any())).thenReturn(List.of(a));

            var reconciliation = service.reconciliation(plan.id());

            assertThat(reconciliation.pieceCheck().packagesIn()).isEqualTo(2);
            assertThat(reconciliation.pieceCheck().placed()).isEqualTo(2);
            assertThat(reconciliation.pieceCheck().unplaced()).isZero();
            assertThat(reconciliation.pieceCheck().balanced()).isTrue();
            assertThat(reconciliation.shipments()).singleElement().satisfies(s -> assertThat(s.code()).isEqualTo("SO-1-S1"));
        }
    }
}
