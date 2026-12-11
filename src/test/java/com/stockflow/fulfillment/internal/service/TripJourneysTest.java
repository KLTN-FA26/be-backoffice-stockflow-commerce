package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.internal.domain.DeliveryFailureReason;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.Journey;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository;
import com.stockflow.support.TripAssignments;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
 * The one path a journey milestone is recorded by (kltn-docs 09 §4.5, BR-51, BR-55, GT-16): the driver taps it on their
 * own trip, the warehouse manager enters it on the driver's behalf with a note; a repeat is answered as recorded before
 * the version is compared; RETURNED completes the trip. The rules themselves are {@code JourneyTest}'s, the database's
 * {@code tools/db/qa/99_journey_milestones.sql}'s.
 */
class TripJourneysTest {

    private static final Instant NOW = Instant.parse("2026-12-11T09:00:00Z");
    private static final UUID HCM = UUID.randomUUID();

    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final DispatchLoadStore store = mock(DispatchLoadStore.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final TrackingMilestoneJpaRepository milestones = mock(TrackingMilestoneJpaRepository.class);
    private final TripJourneys journeys = new TripJourneys(loads, store, shipments, milestones,
            Clock.fixed(NOW, ZoneOffset.UTC));

    /** What the trip's journey holds so far, as the repository answers it. */
    private final List<TrackingMilestoneJpaEntity> recorded = new ArrayList<>();

    private DispatchLoad load;
    private DispatchLoadJpaEntity header;
    private ShipmentJpaEntity shipment;
    private UUID driver;

    @BeforeEach
    void aTripThatLeftWithOneShipment() {
        load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "SFC-HCM-261211-001-4", UUID.randomUUID(), HCM,
                UUID.randomUUID());
        Shipment ready = Shipment.ready(UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(), UUID.randomUUID(), HCM,
                UUID.randomUUID(), 1, null, UUID.randomUUID(), NOW.minusSeconds(7200));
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

        when(loads.lockById(load.id())).thenReturn(Optional.of(header));
        when(loads.findKeyById(load.id())).thenReturn(Optional.of(new DispatchLoadJpaRepository.LoadKey() {
            public UUID getWarehouseId() { return HCM; }
            public UUID getLoadPlanVehicleId() { return load.loadPlanVehicleId(); }
        }));
        when(loads.saveAndFlush(header)).thenReturn(header);
        when(store.load(header)).thenAnswer(i -> load);
        when(store.save(any(), eq(header))).thenAnswer(i -> {
            header.apply(((DispatchLoad) i.getArgument(0)).snapshot());
            return header;
        });
        when(shipments.findByIdIn(anyCollection())).thenAnswer(i -> List.of(shipment));
        when(milestones.findByLoadIdOrderByRecordedAtAscIdAsc(load.id())).thenAnswer(i -> List.copyOf(recorded));
        when(milestones.findByShipmentIdInAndMilestone(anyCollection(), eq("ARRIVED"))).thenAnswer(i ->
                recorded.stream().filter(m -> "ARRIVED".equals(m.getMilestone())).toList());
        when(milestones.saveAndFlush(any())).thenAnswer(i -> {
            recorded.add(i.getArgument(0));
            return i.getArgument(0);
        });
    }

    private static CurrentUser person(UUID id, Role role) {
        return new CurrentUser(id, "u", Set.of(role), Set.of(), DataScope.ALL, Set.of(), Set.of());
    }

    private CurrentUser theDriver() {
        return person(driver, Role.DRIVER);
    }

    private static BusinessException refusal(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return (BusinessException) thrown;
    }

    private TripJourneys.Tapped tap(Journey.Milestone milestone, UUID shipmentId, CurrentUser who) {
        return journeys.tap(load.id(), milestone, shipmentId, header.getVersion(), null, TripJourneys.Tapper.DRIVER, who);
    }

    @Test
    @DisplayName("the driver taps DEPARTED, ARRIVED and - once the shipment has its outcome - RETURNED, which completes "
            + "the trip by them, not on behalf; each written with who, when and no note")
    void theDriversJourney() {
        tap(Journey.Milestone.DEPARTED, null, theDriver());
        tap(Journey.Milestone.ARRIVED, shipment.getId(), theDriver());
        assertThat(recorded).extracting(TrackingMilestoneJpaEntity::getMilestone).containsExactly("DEPARTED", "ARRIVED");
        assertThat(recorded.get(1).getShipmentId()).isEqualTo(shipment.getId());
        assertThat(recorded).allSatisfy(m -> {
            assertThat(m.getRecordedBy()).isEqualTo(driver);
            assertThat(m.getRecordedAt()).isEqualTo(NOW);
            assertThat(m.isEnteredOnBehalf()).isFalse();
            assertThat(m.getNote()).isNull();
            assertThat(m.getCarrierReportedAt()).isNull();
        });
        verify(store, never()).save(any(), any());

        BusinessException pending = refusal(() -> tap(Journey.Milestone.RETURNED, null, theDriver()));
        assertThat(pending.errorCode()).isEqualTo(ErrorCode.TRIP_SHIPMENTS_PENDING);
        assertThat(pending.details()).containsEntry("shipmentCodes", List.of("SO-1-S1"));

        shipment = failed(DeliveryFailureReason.CUSTOMER_ABSENT);
        TripJourneys.Tapped back = tap(Journey.Milestone.RETURNED, null, theDriver());
        assertThat(back.load().status()).isEqualTo(LoadStatus.COMPLETED);
        assertThat(back.load().completion()).isEqualTo(new DispatchLoad.Completion(NOW, driver, false));
        assertThat(header.getStatus()).isEqualTo(LoadStatus.COMPLETED);
        assertThat(header.getCompletedBy()).isEqualTo(driver);
        assertThat(recorded).extracting(TrackingMilestoneJpaEntity::getMilestone)
                .containsExactly("DEPARTED", "ARRIVED", "RETURNED");
    }

    @Test
    @DisplayName("a trip that is not the caller's - another driver's, or none - is LOAD_NOT_FOUND, writing nothing")
    void onlyTheDriversOwnTrip() {
        assertThat(refusal(() -> tap(Journey.Milestone.DEPARTED, null, person(UUID.randomUUID(), Role.DRIVER)))
                .errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        when(loads.lockById(any())).thenReturn(Optional.empty());
        assertThat(refusal(() -> journeys.tap(UUID.randomUUID(), Journey.Milestone.DEPARTED, null, 0L, null,
                TripJourneys.Tapper.DRIVER, theDriver())).errorCode()).isEqualTo(ErrorCode.LOAD_NOT_FOUND);
        verify(milestones, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a repeat is TRACKING_MILESTONE_ALREADY_RECORDED even with a stale version; a new tap with one is "
            + "OPTIMISTIC_LOCK")
    void aRepeatIsAnsweredFirst() {
        long seen = header.getVersion();
        tap(Journey.Milestone.DEPARTED, null, theDriver());
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.DEPARTED, null, seen - 1, null,
                TripJourneys.Tapper.DRIVER, theDriver())).errorCode())
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED);
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.ARRIVED, shipment.getId(), seen - 1, null,
                TripJourneys.Tapper.DRIVER, theDriver())).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.ARRIVED, shipment.getId(), null, null,
                TripJourneys.Tapper.DRIVER, theDriver())).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        assertThat(recorded).hasSize(1);
    }

    @Test
    @DisplayName("GT-16: the warehouse manager enters it on the driver's behalf with a note (required, at most 500), "
            + "recorded by them, enteredOnBehalf; RETURNED completes the trip on behalf")
    void onTheDriversBehalf() {
        CurrentUser manager = person(UUID.randomUUID(), Role.WAREHOUSE_MANAGER);
        for (String none : new String[] {null, " "}) {
            BusinessException refused = refusal(() -> journeys.tap(load.id(), Journey.Milestone.DEPARTED, null,
                    header.getVersion(), none, TripJourneys.Tapper.ON_BEHALF, manager));
            assertThat(refused.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(refused.fieldErrors()).extracting(f -> f.field()).containsExactly("note");
        }
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.DEPARTED, null, header.getVersion(),
                "x".repeat(501), TripJourneys.Tapper.ON_BEHALF, manager)).errorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        journeys.tap(load.id(), Journey.Milestone.DEPARTED, null, header.getVersion(), " Mất sóng ",
                TripJourneys.Tapper.ON_BEHALF, manager);
        TrackingMilestoneJpaEntity entered = recorded.getFirst();
        assertThat(entered.getRecordedBy()).isEqualTo(manager.userId());
        assertThat(entered.isEnteredOnBehalf()).isTrue();
        assertThat(entered.getNote()).isEqualTo("Mất sóng");

        shipment = failed(DeliveryFailureReason.REFUSED);
        TripJourneys.Tapped back = journeys.tap(load.id(), Journey.Milestone.RETURNED, null, header.getVersion(),
                "Xe đã về", TripJourneys.Tapper.ON_BEHALF, manager);
        assertThat(back.load().completion()).isEqualTo(new DispatchLoad.Completion(NOW, manager.userId(), true));
        assertThat(header.isCompletedOnBehalf()).isTrue();
        ArgumentCaptor<TrackingMilestoneJpaEntity> rows = ArgumentCaptor.forClass(TrackingMilestoneJpaEntity.class);
        verify(milestones, org.mockito.Mockito.times(2)).saveAndFlush(rows.capture());
        assertThat(rows.getAllValues()).extracting(TrackingMilestoneJpaEntity::getMilestone)
                .containsExactly("DEPARTED", "RETURNED");
    }

    @Test
    @DisplayName("on behalf, the milestones of before are VALIDATION_FAILED (read-only), and an unknown shipment "
            + "SHIPMENT_NOT_ON_TRIP")
    void theMilestonesOfBeforeAreReadOnly() {
        assertThat(refusal(() -> Journey.Milestone.tapped("PICKED_UP")).errorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        CurrentUser manager = person(UUID.randomUUID(), Role.WAREHOUSE_MANAGER);
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.IN_TRANSIT, null, header.getVersion(),
                "x", TripJourneys.Tapper.ON_BEHALF, manager)).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        journeys.tap(load.id(), Journey.Milestone.DEPARTED, null, header.getVersion(), "x",
                TripJourneys.Tapper.ON_BEHALF, manager);
        assertThat(refusal(() -> journeys.tap(load.id(), Journey.Milestone.ARRIVED, UUID.randomUUID(),
                header.getVersion(), "x", TripJourneys.Tapper.ON_BEHALF, manager)).errorCode())
                .isEqualTo(ErrorCode.SHIPMENT_NOT_ON_TRIP);
    }

    /** The trip's shipment with its outcome now: not delivered, for {@code reason} (fixture; Part 5 is the driver's). */
    private ShipmentJpaEntity failed(DeliveryFailureReason reason) {
        Shipment same = Shipment.ready(shipment.getId(), shipment.getCode(), shipment.getOrderId(), UUID.randomUUID(),
                HCM, UUID.randomUUID(), 1, null, UUID.randomUUID(), NOW.minusSeconds(7200));
        same.handOver(load.id(), false, UUID.randomUUID(), NOW.minusSeconds(3600));
        same.recordFailed(reason, null, UUID.randomUUID(), NOW.minusSeconds(60));
        return FulfillmentFixtures.row(same);
    }
}
