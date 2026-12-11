package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The journey of a trip (kltn-docs 09 §4.5, BR-51, BR-55): DEPARTED once the trip is out, ARRIVED per shipment after it
 * and before the shipment's outcome, RETURNED once nothing waits for an outcome - each once, a repeat answered first.
 */
class JourneyTest {

    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();

    private static Journey.Stop stop(UUID id, String code, ShipmentStatus status) {
        return new Journey.Stop(id, code, status);
    }

    /** A trip out (DISPATCHED) with two shipments still with the driver. */
    private static Journey out(boolean departed, Set<UUID> arrived, ShipmentStatus s1, ShipmentStatus s2) {
        return new Journey("SFC-HCM-261211-001-3", LoadStatus.DISPATCHED, departed, false, arrived,
                List.of(stop(S1, "SO-1-S1", s1), stop(S2, "SO-2-S1", s2)));
    }

    private static BusinessException refusal(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return (BusinessException) thrown;
    }

    private static ErrorCode code(Runnable call) {
        return refusal(call).errorCode();
    }

    @Test
    @DisplayName("the milestones tapped now are DEPARTED, ARRIVED and RETURNED, any case; those of before and anything "
            + "else are 400 on milestone")
    void theMilestonesTapped() {
        assertThat(Journey.Milestone.tapped(" departed ")).isEqualTo(Journey.Milestone.DEPARTED);
        assertThat(Journey.Milestone.tapped("ARRIVED")).isEqualTo(Journey.Milestone.ARRIVED);
        assertThat(Journey.Milestone.tapped("Returned")).isEqualTo(Journey.Milestone.RETURNED);
        for (String other : new String[] {null, "", "PICKED_UP", "IN_TRANSIT", "DELIVERED", "RETURNING"}) {
            BusinessException e = refusal(() -> Journey.Milestone.tapped(other));
            assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("milestone");
        }
        assertThat(Journey.Milestone.PICKED_UP.ofBefore()).isTrue();
        assertThat(Journey.Milestone.IN_TRANSIT.ofBefore()).isTrue();
        assertThat(Journey.Milestone.DEPARTED.ofBefore()).isFalse();
        Journey journey = out(false, Set.of(), ShipmentStatus.HANDED_OVER, ShipmentStatus.HANDED_OVER);
        assertThat(code(() -> journey.require(Journey.Milestone.PICKED_UP, null)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("DEPARTED: only a trip that is out - not ASSIGNED, not COMPLETED - and once")
    void departed() {
        for (LoadStatus status : LoadStatus.values()) {
            Journey journey = new Journey("T", status, false, false, Set.of(), List.of());
            if (status == LoadStatus.DISPATCHED) {
                assertThat(journey.canDepart()).isTrue();
                assertThatCode(() -> journey.require(Journey.Milestone.DEPARTED, null)).doesNotThrowAnyException();
            } else {
                assertThat(journey.canDepart()).as(status.name()).isFalse();
                assertThat(code(() -> journey.require(Journey.Milestone.DEPARTED, null))).as(status.name())
                        .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);
            }
        }
        Journey again = out(true, Set.of(), ShipmentStatus.HANDED_OVER, ShipmentStatus.HANDED_OVER);
        assertThat(again.canDepart()).isFalse();
        assertThat(code(() -> again.require(Journey.Milestone.DEPARTED, null)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED);
        Journey backAlready = new Journey("T", LoadStatus.COMPLETED, true, true, Set.of(), List.of());
        assertThat(code(() -> backAlready.require(Journey.Milestone.DEPARTED, null)))
                .as("a repeat is answered as recorded before the status").isEqualTo(
                        ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED);
    }

    @Test
    @DisplayName("ARRIVED: a shipment on the trip (SHIPMENT_NOT_ON_TRIP), after DEPARTED (TRIP_NOT_DEPARTED), before its "
            + "outcome (SHIPMENT_ALREADY_SETTLED), once per shipment - on any trip - and naming one (400)")
    void arrived() {
        Journey notYet = out(false, Set.of(), ShipmentStatus.HANDED_OVER, ShipmentStatus.HANDED_OVER);
        assertThat(notYet.canArrive(S1)).isFalse();
        assertThat(code(() -> notYet.require(Journey.Milestone.ARRIVED, S1))).isEqualTo(ErrorCode.TRIP_NOT_DEPARTED);

        Journey journey = out(true, Set.of(S2), ShipmentStatus.HANDED_OVER, ShipmentStatus.DELIVERED);
        assertThat(journey.canArrive(S1)).isTrue();
        assertThatCode(() -> journey.require(Journey.Milestone.ARRIVED, S1)).doesNotThrowAnyException();
        assertThat(journey.canArrive(S2)).isFalse();
        assertThat(code(() -> journey.require(Journey.Milestone.ARRIVED, S2)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED);
        assertThat(code(() -> journey.require(Journey.Milestone.ARRIVED, UUID.randomUUID())))
                .isEqualTo(ErrorCode.SHIPMENT_NOT_ON_TRIP);
        BusinessException none = refusal(() -> journey.require(Journey.Milestone.ARRIVED, null));
        assertThat(none.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(none.fieldErrors()).extracting(f -> f.field()).containsExactly("shipmentId");

        Journey settled = out(true, Set.of(), ShipmentStatus.DELIVERY_FAILED, ShipmentStatus.HANDED_OVER);
        assertThat(settled.canArrive(S1)).isFalse();
        assertThat(code(() -> settled.require(Journey.Milestone.ARRIVED, S1)))
                .isEqualTo(ErrorCode.SHIPMENT_ALREADY_SETTLED);

        Journey back = new Journey("T", LoadStatus.COMPLETED, true, true, Set.of(),
                List.of(stop(S1, "SO-1-S1", ShipmentStatus.HANDED_OVER)));
        assertThat(code(() -> back.require(Journey.Milestone.ARRIVED, S1)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);

        Journey spread = out(true, Set.of(), ShipmentStatus.READY_TO_DISPATCH, ShipmentStatus.HANDED_OVER);
        assertThat(spread.canArrive(S1)).as("LP-3: part of it on a vehicle that left first, no outcome yet").isTrue();
    }

    @Test
    @DisplayName("RETURNED (BR-55): after DEPARTED, once no shipment waits for its outcome - the refusal names them, by "
            + "code - and once")
    void returned() {
        Journey notYet = out(false, Set.of(), ShipmentStatus.DELIVERED, ShipmentStatus.DELIVERED);
        assertThat(notYet.canReturn()).isFalse();
        assertThat(code(() -> notYet.require(Journey.Milestone.RETURNED, null))).isEqualTo(ErrorCode.TRIP_NOT_DEPARTED);

        Journey pending = out(true, Set.of(), ShipmentStatus.HANDED_OVER, ShipmentStatus.DELIVERED);
        assertThat(pending.canReturn()).isFalse();
        assertThat(pending.pendingShipmentCodes()).containsExactly("SO-1-S1");
        BusinessException refused = refusal(() -> pending.require(Journey.Milestone.RETURNED, null));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.TRIP_SHIPMENTS_PENDING);
        assertThat(refused.details()).containsEntry("shipmentCodes", List.of("SO-1-S1"));

        Journey spread = out(true, Set.of(), ShipmentStatus.READY_TO_DISPATCH, ShipmentStatus.DELIVERED);
        assertThat(spread.pendingShipmentCodes()).as("LP-3: no outcome yet").containsExactly("SO-1-S1");

        Journey done = out(true, Set.of(S1), ShipmentStatus.DELIVERED, ShipmentStatus.DELIVERY_FAILED);
        assertThat(done.pendingShipmentCodes()).isEmpty();
        assertThat(done.canReturn()).isTrue();
        assertThatCode(() -> done.require(Journey.Milestone.RETURNED, null)).doesNotThrowAnyException();

        Journey back = new Journey("T", LoadStatus.COMPLETED, true, true, Set.of(), List.of());
        assertThat(back.canReturn()).isFalse();
        assertThat(code(() -> back.require(Journey.Milestone.RETURNED, null)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_ALREADY_RECORDED);
        Journey assigned = new Journey("T", LoadStatus.ASSIGNED, false, false, Set.of(), List.of());
        assertThat(code(() -> assigned.require(Journey.Milestone.RETURNED, null)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);
    }
}
