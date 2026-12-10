package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.LoadPlanPreviewKind;
import com.stockflow.fulfillment.internal.domain.LoadPlanStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanPreviewJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.LoadNumbers;
import com.stockflow.fulfillment.internal.repository.LoadPlanJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanNumbers;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanPreviewJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanStore;
import com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.TRUCK_TYPE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A calculation shown before it is stored (XEP-THU, owner decision 04/12/2026): the orchestration of
 * {@link LoadPlanService#previewCalculation}, {@code previewVehicle}, {@code acceptPreview} and {@code discardPreview}
 * and what each writes. The planner is {@code LoadPlannerTest}'s, the plan's own rules {@code LoadPlanTest}'s, the
 * direct calculation {@code LoadPlanServiceTest}'s and the HTTP flow {@code LoadPlanIntegrationTest}'s; the stored
 * answer's round trip is {@code LoadPlanPreviewStoreTest}'s.
 *
 * <p>The plan fixture is PLANNED with one vehicle ({@code plannedPlan}). {@code store.load} answers a fresh copy each
 * time, as the real store does, so a step that changes "the plan it loaded" changes nothing the test holds.</p>
 */
class LoadPlanPreviewServiceTest {

    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules()
            .serializationInclusion(JsonInclude.Include.NON_NULL).build();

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
    private final LoadNumbers loadNumbers = mock(LoadNumbers.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final com.stockflow.identity.api.IdentityService identities = mock(com.stockflow.identity.api.IdentityService.class);
    private final LoadPlanEstimateComparison estimates = mock(LoadPlanEstimateComparison.class);
    private final PickJpaRepository picks = mock(PickJpaRepository.class);
    private final ParcelContents packageLines = mock(ParcelContents.class);
    private final DispatchLoadShipmentJpaRepository loadMembers = mock(DispatchLoadShipmentJpaRepository.class);
    private final CartonMeasures cartonMeasures = mock(CartonMeasures.class);
    private final ConsolidationSettings consolidation = mock(ConsolidationSettings.class);

    private final RecordingTransactions transactions = new RecordingTransactions();
    /** The table of previews, in memory: what the repository's statements do to it. */
    private final Map<UUID, LoadPlanPreviewJpaEntity> rows = new LinkedHashMap<>();
    private final LoadPlanPreviewJpaRepository previewRows = mock(LoadPlanPreviewJpaRepository.class);
    private final LoadPlanPreviewStore previewStore = new LoadPlanPreviewStore(previewRows, JSON, Duration.ofMinutes(30));

    private final CurrentUser actor = FulfillmentFixtures.user();
    private final List<Boolean> activeDuringSearch = new ArrayList<>();
    private final List<List<String>> eventsAtSearch = new ArrayList<>();
    private int searches;

    private FulfillmentFixtures.PlannedPlan planned;
    private LoadPlan plan;
    private LoadPlanJpaEntity header;
    private LoadPlanService service;

    @BeforeEach
    void aPlannedPlanAndAnEmptyTableOfPreviews() {
        planned = FulfillmentFixtures.plannedPlan(2, 1);
        when(consolidation.allowed()).thenReturn(true);
        service = serviceAt(NOW);
        when(store.save(any(), any(), any())).thenAnswer(call -> {
            LoadPlanJpaEntity saved = call.getArgument(1);
            saved.apply(call.<LoadPlan>getArgument(0).snapshot(), call.getArgument(2));
            return saved;
        });
        useAsStoredPlan(planned.plan());
        VehicleTypeJpaEntity truckType = new VehicleTypeJpaEntity(TRUCK_TYPE, "TRUCK-TEST");
        truckType.apply("Truck", "TRUCK", 2000, 1000, 1000, 0, null, null, new BigDecimal("1000"), "ACTIVE");
        fleetCounts.put(truckType.getId(), 1);
        when(vehicleTypes.findAllById(any())).thenReturn(List.of(truckType));
        when(parcels.of(any())).thenAnswer(call -> parcelsOf(call.getArgument(0), "100"));
        when(loads.findByLoadPlanVehicleIdIn(any())).thenReturn(List.of());
        when(previewRows.save(any())).thenAnswer(call -> {
            LoadPlanPreviewJpaEntity row = call.getArgument(0);
            rows.put(row.getId(), row);
            return row;
        });
        when(previewRows.findById(any())).thenAnswer(call -> Optional.ofNullable(rows.get(call.<UUID>getArgument(0))));
        when(previewRows.deleteOf(any(), any())).thenAnswer(call -> {
            int before = rows.size();
            rows.values().removeIf(r -> r.getLoadPlanId().equals(call.getArgument(0))
                    && r.getCreatedBy().equals(call.getArgument(1)));
            return before - rows.size();
        });
        when(previewRows.deleteOwn(any(), any(), any())).thenAnswer(call -> {
            LoadPlanPreviewJpaEntity row = rows.get(call.<UUID>getArgument(0));
            if (row != null && row.getLoadPlanId().equals(call.getArgument(1))
                    && row.getCreatedBy().equals(call.getArgument(2))) {
                rows.remove(row.getId());
                return 1;
            }
            return 0;
        });
        org.mockito.Mockito.doAnswer(call -> rows.remove(call.<LoadPlanPreviewJpaEntity>getArgument(0).getId()))
                .when(previewRows).delete(any());
    }

    private LoadPlanService serviceAt(Instant at) {
        LoadPlanService built = new LoadPlanService(plans, members, planVehicles, store, numbers, parcels, packages,
                shipments, shipmentLocks, vehicleTypes, availableVehicles, loads, loadStore, loadNumbers, warehouses, identities, estimates,
                picks, packageLines, loadMembers, cartonMeasures, Clock.fixed(at, ZoneOffset.UTC), Duration.ofSeconds(2),
                Duration.ofSeconds(12), transactions);
        built.consolidationSettings(consolidation);
        built.previewStore(previewStore);
        built.solveWith(watched());
        return built;
    }

    /** The plan the tests read from its rows; {@code store.load} copies it, so no step changes the fixture itself. */
    private void useAsStoredPlan(LoadPlan stored) {
        plan = stored;
        header = new LoadPlanJpaEntity(plan.snapshot());
        header.apply(plan.snapshot(), NOW);
        when(plans.lockById(plan.id())).thenReturn(Optional.of(header));
        when(plans.findById(plan.id())).thenReturn(Optional.of(header));
        when(store.load(header)).thenAnswer(call -> LoadPlan.restore(plan.snapshot()));
    }

    /** The parcels of the plan's cartons: sealed cubes, {@code cm} a side and 100 kg. */
    private Map<UUID, LoadPlanParcels.Parcel> parcelsOf(java.util.Collection<UUID> ids, String cm) {
        Map<UUID, LoadPlanParcels.Parcel> out = new LinkedHashMap<>();
        int no = 1;
        for (UUID id : ids) {
            PackageJpaEntity row = new PackageJpaEntity(id, UUID.randomUUID(), no, "PKG-" + no++);
            FulfillmentFixtures.applyCarton(row, PackageStatus.SEALED, planned.shipmentId(), new BigDecimal("100"),
                    new BigDecimal(cm), new BigDecimal(cm), new BigDecimal(cm));
            out.put(id, new LoadPlanParcels.Parcel(row, null, null, LoadPlanParcels.carton(row, "CUBE"), "CUBE"));
        }
        return out;
    }

    /** The real planner, watched: whether a transaction was open when it ran, and what had run before it. */
    private Function<LoadPlanRequest, LoadPlanResult> watched() {
        return watched(() -> { });
    }

    private Function<LoadPlanRequest, LoadPlanResult> watched(Runnable meanwhile) {
        var planner = new LoadPlanner();
        return request -> {
            searches++;
            activeDuringSearch.add(TransactionSynchronizationManager.isActualTransactionActive());
            eventsAtSearch.add(List.copyOf(transactions.events));
            meanwhile.run();
            return planner.plan(request);
        };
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
    @DisplayName("previewing the whole plan: shown, and nothing of the plan written")
    class PreviewingThePlan {

        @Test
        @DisplayName("the search runs with no transaction; the first step is rolled back, the second stores the preview only")
        void searchesWithNoTransactionAndWritesNothing() {
            long versionBefore = header.getVersion();
            List<UUID> vehiclesBefore = plan.activeVehicles().stream().map(LoadPlan.Vehicle::id).toList();

            var preview = service.previewCalculation(plan.id(), 0L, null, actor);

            assertThat(activeDuringSearch).containsExactly(false);
            assertThat(eventsAtSearch).containsExactly(List.of("begin write", "rollback"));
            assertThat(transactions.events).containsExactly("begin write", "rollback", "begin write", "commit");
            // The plan is as it was: no save, no row lock, version, vehicles, members and status unchanged.
            verify(store, never()).save(any(), any(), any());
            verify(plans, never()).lockById(any());
            verify(cartonMeasures, never()).refreshForPlanning(any());
            assertThat(header.getVersion()).isEqualTo(versionBefore);
            assertThat(header.getSolverMeta()).isNullOrEmpty();
            assertThat(plan.activeVehicles()).extracting(LoadPlan.Vehicle::id).containsExactlyElementsOf(vehiclesBefore);
            assertThat(plan.status()).isEqualTo(LoadPlanStatus.PLANNED);
            // What it shows.
            assertThat(preview.kind()).isEqualTo("PLAN");
            assertThat(preview.vehicleSeq()).isNull();
            assertThat(preview.baseVersion()).isZero();
            assertThat(preview.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
            assertThat(preview.plan().status()).isEqualTo("PLANNED");
            assertThat(preview.plan().version()).isZero();
            assertThat(preview.plan().placedCount()).isEqualTo(2);
            assertThat(preview.plan().solverMeta()).containsKey("algorithm");
            assertThat(preview.plan().vehicles()).singleElement().satisfies(v -> {
                assertThat(v.loadPlanVehicleId()).isNotIn(vehiclesBefore);
                assertThat(v.load()).isNull();
            });
            assertThat(preview.layouts()).singleElement().satisfies(l -> assertThat(l.boxes()).hasSize(2));
            assertThat(rows).containsOnlyKeys(preview.previewId());
            assertThat(rows.get(preview.previewId()).getKind()).isEqualTo(LoadPlanPreviewKind.PLAN);
            assertThat(rows.get(preview.previewId()).getBaseVersion()).isZero();
        }

        @Test
        @DisplayName("a plan that changed during the search: OPTIMISTIC_LOCK in the write step, nothing stored")
        void failsCleanlyWhenThePlanChangedMeanwhile() {
            service.solveWith(watched(() -> ReflectionTestUtils.setField(header, "version", 1L)));

            assertThat(refusal(() -> service.previewCalculation(plan.id(), 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

            assertThat(transactions.events).containsExactly("begin write", "rollback", "begin write", "rollback");
            assertThat(rows).isEmpty();
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("a stale version is refused in the first step, before any search")
        void staleVersionIsRefusedBeforeTheSearch() {
            assertThat(refusal(() -> service.previewCalculation(plan.id(), 7L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

            assertThat(searches).isZero();
            assertThat(transactions.events).containsExactly("begin write", "rollback");
            assertThat(rows).isEmpty();
        }

        @Test
        @DisplayName("a confirmed plan is not calculated: INVALID_LOAD_PLAN_TRANSITION, as the direct calculation says")
        void aConfirmedPlanIsRefused() {
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());

            assertThat(refusal(() -> service.previewCalculation(plan.id(), 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
            assertThat(searches).isZero();
        }

        @Test
        @DisplayName("with inputs: the same checks and writes as the inputs step run in the first step and are rolled "
                + "back with it - the orders' tasks are locked, the plan's own row never is")
        void withInputsTheWritesAreRolledBack() {
            ShipmentJpaEntity row = shipmentWithParcels(2);

            var preview = service.previewCalculation(plan.id(), 0L, inputsOf(row), actor);

            assertThat(preview.kind()).isEqualTo("PLAN_WITH_INPUTS");
            assertThat(preview.plan().shipments()).singleElement()
                    .satisfies(s -> assertThat(s.shipmentId()).isEqualTo(row.getId()));
            assertThat(preview.plan().packageCount()).isEqualTo(2);
            // The carton specs were refreshed for planning inside the trial, which was rolled back.
            verify(cartonMeasures).refreshForPlanning(any());
            assertThat(eventsAtSearch).containsExactly(List.of("begin write", "rollback"));
            assertThat(activeDuringSearch).containsExactly(false);
            verify(picks).lockAllByOrderId(row.getOrderId());
            verify(plans, never()).lockById(any());
            verify(store, never()).save(any(), any(), any());
            // The stored plan still holds its own shipment, PLANNED, with its vehicle.
            assertThat(plan.status()).isEqualTo(LoadPlanStatus.PLANNED);
            assertThat(plan.activeVehicles()).hasSize(1);
            assertThat(plan.activePackageIds()).containsExactlyInAnyOrderElementsOf(planned.cartons().keySet());
            assertThat(rows.get(preview.previewId()).getInputs()).isNotNull();
            assertThat(rows.get(preview.previewId()).getKind()).isEqualTo(LoadPlanPreviewKind.PLAN_WITH_INPUTS);
        }

        @Test
        @DisplayName("with inputs a shipment that no longer waits for dispatch is refused as the inputs step refuses it")
        void inputsAreCheckedAsTheInputsStepChecksThem() {
            ShipmentJpaEntity row = shipmentWithParcels(2, ShipmentStatus.CANCELLED);

            assertThat(refusal(() -> service.previewCalculation(plan.id(), 0L, inputsOf(row), actor)).errorCode())
                    .isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);
            assertThat(rows).isEmpty();
            assertThat(searches).isZero();
        }

        @Test
        @DisplayName("one live preview per plan and user: a new one replaces the user's older, another user's stays")
        void oneLivePreviewPerUser() {
            var first = service.previewCalculation(plan.id(), 0L, null, actor);
            var second = service.previewCalculation(plan.id(), 0L, null, actor);
            CurrentUser other = FulfillmentFixtures.user();
            var othersPreview = service.previewCalculation(plan.id(), 0L, null, other);

            assertThat(rows).containsOnlyKeys(second.previewId(), othersPreview.previewId());
            assertThat(refusal(() -> service.acceptPreview(plan.id(), first.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("previewing one vehicle")
    class PreviewingAVehicle {

        @Test
        @DisplayName("a short read step, the search with no transaction, a short write step: the whole plan is shown")
        void searchesWithNoTransaction() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());
            UUID onTheTray = planned.plan().unplacedPackageIds().iterator().next();

            var preview = service.previewVehicle(plan.id(), 1, 0L, List.of(onTheTray), actor);

            assertThat(activeDuringSearch).containsExactly(false);
            assertThat(eventsAtSearch).containsExactly(List.of("begin read", "commit"));
            assertThat(transactions.events).containsExactly("begin read", "commit", "begin write", "commit");
            verify(store, never()).save(any(), any(), any());
            verify(plans, never()).lockById(any());
            assertThat(preview.kind()).isEqualTo("VEHICLE");
            assertThat(preview.vehicleSeq()).isEqualTo(1);
            assertThat(preview.baseVersion()).isZero();
            assertThat(preview.plan().vehicles()).hasSize(1);
            assertThat(preview.plan().placedCount()).isEqualTo(2);
            assertThat(preview.plan().unplacedCount()).isEqualTo(1);
            assertThat(preview.layouts()).hasSize(1);
            var stored = previewStore.resultOf(rows.get(preview.previewId()));
            assertThat(stored.addPackageIds()).containsExactly(onTheTray);
            assertThat(stored.given()).hasSize(3).contains(onTheTray);
        }

        @Test
        @DisplayName("only a PLANNED plan, an existing vehicle, and a parcel that is on the tray")
        void theRefusalsOfTheDirectRecalculation() {
            UUID placed = planned.cartons().keySet().iterator().next();

            assertThat(refusal(() -> service.previewVehicle(plan.id(), 9, 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_VEHICLE_NOT_FOUND);
            var notOnTheTray = refusal(() -> service.previewVehicle(plan.id(), 1, 0L, List.of(placed), actor));
            assertThat(notOnTheTray.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(notOnTheTray.fieldErrors()).extracting(f -> f.code()).containsExactly("LOAD_PLAN_PACKAGE_NOT_ON_TRAY");
            planned.plan().acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
            planned.plan().confirm(planned.dispatcher(), NOW, planned.cartons());
            assertThat(refusal(() -> service.previewVehicle(plan.id(), 1, 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_LOAD_PLAN_TRANSITION);
            assertThat(rows).isEmpty();
        }

        @Test
        @DisplayName("a plan that changed during the search: OPTIMISTIC_LOCK, nothing stored")
        void failsCleanlyWhenThePlanChangedMeanwhile() {
            service.solveWith(watched(() -> ReflectionTestUtils.setField(header, "version", 1L)));

            assertThat(refusal(() -> service.previewVehicle(plan.id(), 1, 0L, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(rows).isEmpty();
        }
    }

    @Nested
    @DisplayName("accepting a preview: the stored answer, applied once, by its creator, on its version")
    class Accepting {

        @Test
        @DisplayName("the plan saved is the preview's: the planner is not run again, the preview is gone, the audit says what it was")
        void savesExactlyTheStoredResult() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);
            int searchesBefore = searches;

            var accepted = service.acceptPreview(plan.id(), preview.previewId(), 0L, actor);

            assertThat(searches).isEqualTo(searchesBefore);
            verify(store).save(any(), eq(header), eq(NOW));
            assertThat(accepted.kind()).isEqualTo("PLAN");
            assertThat(accepted.vehicleSeq()).isNull();
            assertThat(accepted.plan().status()).isEqualTo("PLANNED");
            assertThat(accepted.plan().packages()).isEqualTo(preview.plan().packages());
            assertThat(accepted.plan().vehicles()).extracting(v -> v.vehicleTypeId() + ":" + v.packageCount()
                    + ":" + v.usedVolumeMm3()).isEqualTo(preview.plan().vehicles().stream()
                    .map(v -> v.vehicleTypeId() + ":" + v.packageCount() + ":" + v.usedVolumeMm3()).toList());
            assertThat(header.getSolverMeta()).isEqualTo(preview.plan().solverMeta());
            assertThat(rows).isEmpty();
            // Calculated by whoever accepted it, when they did.
            assertThat(accepted.plan().calculatedAt()).isEqualTo(NOW);
        }

        @Test
        @DisplayName("accepted once: the second time the preview is gone, LOAD_PLAN_PREVIEW_NOT_FOUND")
        void onlyOnce() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);
            service.acceptPreview(plan.id(), preview.previewId(), 0L, actor);

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
        }

        @Test
        @DisplayName("another user's preview, another plan's, one that never existed: LOAD_PLAN_PREVIEW_NOT_FOUND")
        void onlyTheCreatorOfThisPlansPreview() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L,
                    FulfillmentFixtures.user())).errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
            assertThat(refusal(() -> service.acceptPreview(UUID.randomUUID(), preview.previewId(), 0L, actor))
                    .errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
            assertThat(refusal(() -> service.acceptPreview(plan.id(), UUID.randomUUID(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
            verify(store, never()).save(any(), any(), any());
            assertThat(rows).containsOnlyKeys(preview.previewId());
        }

        @Test
        @DisplayName("an expired preview (30 minutes) is LOAD_PLAN_PREVIEW_NOT_FOUND; one a second short of it is accepted")
        void expires() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);

            LoadPlanService late = serviceAt(NOW.plus(Duration.ofMinutes(30)));
            assertThat(refusal(() -> late.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_NOT_FOUND);
            verify(store, never()).save(any(), any(), any());

            LoadPlanService justInTime = serviceAt(NOW.plus(Duration.ofMinutes(30)).minusSeconds(1));
            assertThat(justInTime.acceptPreview(plan.id(), preview.previewId(), 0L, actor).plan().status())
                    .isEqualTo("PLANNED");
        }

        @Test
        @DisplayName("the plan moved: not the version the dispatcher sent is OPTIMISTIC_LOCK; the version sent but not "
                + "the preview's is LOAD_PLAN_PREVIEW_STALE")
        void theVersionsMustAgree() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);
            ReflectionTestUtils.setField(header, "version", 1L);

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 1L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_STALE);
            verify(store, never()).save(any(), any(), any());
            assertThat(rows).containsOnlyKeys(preview.previewId());
        }

        @Test
        @DisplayName("a parcel the plan no longer holds - the answer no longer describes it: LOAD_PLAN_PREVIEW_STALE")
        void theParcelsMustBeTheSame() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);
            plan.removeShipment(planned.shipmentId(), NOW);

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_STALE);
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("cartons that no longer fit where the preview put them (a spec corrected meanwhile): "
                + "LOAD_PLAN_PREVIEW_STALE")
        void theLayoutMustPassTheLoadingRulesWithTheCartonsAsTheyAreNow() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);
            org.mockito.Mockito.doAnswer(call -> parcelsOf(call.getArgument(0), "150")).when(parcels).of(any());

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_STALE);
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("a vehicle preview is applied as it was shown, the parcel taken from the tray included")
        void aVehiclePreviewIsApplied() {
            planned = FulfillmentFixtures.plannedPlan(3, 1);
            useAsStoredPlan(planned.plan());
            // One truck of the type: two cartons ride, the third waits on the tray and is offered to the vehicle.
            UUID onTheTray = planned.plan().unplacedPackageIds().iterator().next();
            var preview = service.previewVehicle(plan.id(), 1, 0L, List.of(onTheTray), actor);

            var accepted = service.acceptPreview(plan.id(), preview.previewId(), 0L, actor);

            assertThat(accepted.kind()).isEqualTo("VEHICLE");
            assertThat(accepted.vehicleSeq()).isEqualTo(1);
            assertThat(accepted.plan().packages()).isEqualTo(preview.plan().packages());
            verify(store).save(any(), eq(header), eq(NOW));
            assertThat(rows).isEmpty();
        }

        @Test
        @DisplayName("a vehicle that no longer holds what it was solved with: LOAD_PLAN_PREVIEW_STALE")
        void aVehicleMustHoldWhatItWasSolvedWith() {
            var preview = service.previewVehicle(plan.id(), 1, 0L, null, actor);
            List<UUID> ids = List.copyOf(planned.cartons().keySet());
            LoadPlan.Placed keep = plan.activeVehicles().getFirst().placements().stream()
                    .filter(p -> p.packageId().equals(ids.get(0))).findFirst().orElseThrow();
            plan.editPlacements(List.of(new LoadPlan.VehicleEdit(1, List.of(keep))), List.of(ids.get(1)),
                    planned.cartons(), NOW);

            assertThat(refusal(() -> service.acceptPreview(plan.id(), preview.previewId(), 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_PREVIEW_STALE);
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("with inputs: the orders' tasks are locked before the plan's row, the inputs are applied for real "
                + "and the plan saved as PLANNED with the previewed layout")
        void inputsAreAppliedUnderTheLockOrderOfTheInputsStep() {
            ShipmentJpaEntity row = shipmentWithParcels(2);
            var preview = service.previewCalculation(plan.id(), 0L, inputsOf(row), actor);
            org.mockito.Mockito.clearInvocations(picks, plans, cartonMeasures);

            var accepted = service.acceptPreview(plan.id(), preview.previewId(), 0L, actor);

            InOrder order = inOrder(picks, plans, cartonMeasures);
            order.verify(picks).lockAllByOrderId(row.getOrderId());
            order.verify(plans).lockById(plan.id());
            order.verify(cartonMeasures).refreshForPlanning(any());
            assertThat(accepted.kind()).isEqualTo("PLAN_WITH_INPUTS");
            assertThat(accepted.plan().status()).isEqualTo("PLANNED");
            assertThat(accepted.plan().shipments()).singleElement()
                    .satisfies(s -> assertThat(s.shipmentId()).isEqualTo(row.getId()));
            assertThat(accepted.plan().packages()).isEqualTo(preview.plan().packages());
            verify(store).save(any(), eq(header), eq(NOW));
        }
    }

    @Nested
    @DisplayName("discarding a preview")
    class Discarding {

        @Test
        @DisplayName("the creator's own preview goes; anyone else's stays; twice is the same as once")
        void onlyTheCreatorsOwn() {
            var preview = service.previewCalculation(plan.id(), 0L, null, actor);

            service.discardPreview(plan.id(), preview.previewId(), FulfillmentFixtures.user());
            assertThat(rows).containsOnlyKeys(preview.previewId());

            service.discardPreview(plan.id(), preview.previewId(), actor);
            service.discardPreview(plan.id(), preview.previewId(), actor);
            assertThat(rows).isEmpty();
            verify(store, never()).save(any(), any(), any());
        }

        @Test
        @DisplayName("a plan that does not exist is LOAD_PLAN_NOT_FOUND, not a silent success")
        void thePlanMustExist() {
            UUID unknown = UUID.randomUUID();
            when(plans.findById(unknown)).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.discardPreview(unknown, UUID.randomUUID(), actor)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_PLAN_NOT_FOUND);
        }
    }

    // ---- inputs fixtures ---------------------------------------------------------------------------------------

    /** A READY_TO_DISPATCH shipment of the plan's warehouse with {@code count} sealed 1 m cubes, free to plan. */
    private ShipmentJpaEntity shipmentWithParcels(int count) {
        return shipmentWithParcels(count, ShipmentStatus.READY_TO_DISPATCH);
    }

    private ShipmentJpaEntity shipmentWithParcels(int count, ShipmentStatus status) {
        var s = com.stockflow.fulfillment.internal.domain.Shipment.ready(UUID.randomUUID(), "SO-2-S1",
                UUID.randomUUID(), UUID.randomUUID(), WAREHOUSE, null, count, null, actor.userId(), NOW);
        if (status == ShipmentStatus.CANCELLED) {
            s.cancel("x", actor.userId(), NOW);
        }
        ShipmentJpaEntity row = FulfillmentFixtures.row(s);
        when(shipmentLocks.lock(any())).thenReturn(List.of(row));
        when(shipmentLocks.ordersOf(any())).thenReturn(List.of(row.getOrderId()));
        List<PackageJpaEntity> sealed = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            sealed.add(FulfillmentFixtures.parcel(row.getId(), i, "100", "100", "100", "100"));
        }
        when(packages.findByShipmentIdOrderByPackageNoAsc(row.getId())).thenReturn(sealed);
        Map<UUID, LoadPlanParcels.Parcel> described = new LinkedHashMap<>();
        sealed.forEach(p -> described.put(p.getId(), new LoadPlanParcels.Parcel(p, row, null,
                LoadPlanParcels.carton(p, "CUBE"), "CUBE")));
        when(parcels.describe(any())).thenReturn(described);
        org.mockito.Mockito.doAnswer(call -> {
            Map<UUID, LoadPlanParcels.Parcel> out = new LinkedHashMap<>();
            for (UUID id : call.<java.util.Collection<UUID>>getArgument(0)) {
                out.put(id, described.containsKey(id) ? described.get(id) : parcelsOf(List.of(id), "100").get(id));
            }
            return out;
        }).when(parcels).of(any());
        return row;
    }

    private LoadPlans.Inputs inputsOf(ShipmentJpaEntity row) {
        return new LoadPlans.Inputs(0L, List.of(row.getId()), List.of(TRUCK_TYPE), null, null);
    }
}
