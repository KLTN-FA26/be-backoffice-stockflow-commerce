package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The warehouse manager's correction of a delivery result (kltn-docs 09 §4.3 step 10, §5.1; E17; P6 q1, q2): every
 * direction between the three results and the cartons of a delivery with exceptions, the shape of the new result as a
 * driver's record of it, the order not completed, nothing unchanged, no carton back in the warehouse received.
 */
class OutcomeCorrectionTest {

    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();
    private static final UUID C = UUID.randomUUID();
    private static final Set<UUID> VEHICLE = Set.of(A, B, C);
    private static final List<UUID> FILES = List.of(UUID.randomUUID());

    private static DeliveryRecording.Carton carton(UUID id, DeliveryRecording.CartonOutcome outcome,
                                                   DeliveryRecording.RefusalReason why, boolean photo) {
        return new DeliveryRecording.Carton(id, outcome, why, photo ? List.of(UUID.randomUUID()) : List.of(), null);
    }

    private static List<DeliveryRecording.Carton> twoReceivedOneMissing() {
        return List.of(carton(A, DeliveryRecording.CartonOutcome.RECEIVED, null, false),
                carton(B, DeliveryRecording.CartonOutcome.RECEIVED, null, false),
                carton(C, DeliveryRecording.CartonOutcome.MISSING, null, false));
    }

    private static OutcomeCorrection.Request request(ShipmentStatus outcome, List<DeliveryRecording.Carton> cartons) {
        return new OutcomeCorrection.Request(outcome, "biên bản ghi sai", FILES, null,
                outcome == ShipmentStatus.DELIVERY_FAILED ? DeliveryFailureReason.CUSTOMER_ABSENT : null, null,
                cartons, List.of());
    }

    private static OutcomeCorrection.Current current(ShipmentStatus status) {
        return new OutcomeCorrection.Current(status, Map.of(), true);
    }

    private static Map<UUID, OutcomeCorrection.CartonState> states(List<DeliveryRecording.Carton> cartons) {
        Map<UUID, OutcomeCorrection.CartonState> states = new LinkedHashMap<>();
        cartons.forEach(c -> states.put(c.packageId(), new OutcomeCorrection.CartonState(c.outcome(),
                c.refusalReason())));
        return states;
    }

    @Test
    @DisplayName("DELIVERED → DELIVERED_WITH_EXCEPTIONS: 3 received before, 2 after, the cartons rewritten")
    void deliveredToExceptions() {
        OutcomeCorrection.Checked checked = OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, twoReceivedOneMissing()),
                current(ShipmentStatus.DELIVERED), VEHICLE, Set.of(C), Set.of());

        assertThat(checked.receivedBefore()).isEqualTo(3);
        assertThat(checked.receivedAfter()).isEqualTo(2);
        assertThat(checked.cartonsChanged()).isTrue();
    }

    @Test
    @DisplayName("DELIVERED_WITH_EXCEPTIONS → DELIVERED: every carton received, the rows in force superseded")
    void exceptionsToDelivered() {
        OutcomeCorrection.Current before = new OutcomeCorrection.Current(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS,
                states(twoReceivedOneMissing()), true);
        OutcomeCorrection.Checked checked = OutcomeCorrection.check(request(ShipmentStatus.DELIVERED, List.of()),
                before, VEHICLE, Set.of(), Set.of());

        assertThat(checked.receivedBefore()).isEqualTo(2);
        assertThat(checked.receivedAfter()).isEqualTo(3);
        assertThat(checked.cartonsChanged()).isTrue();
    }

    @Test
    @DisplayName("DELIVERY_FAILED → DELIVERED: 0 before, every carton after; DELIVERED → DELIVERY_FAILED: 0 after")
    void failureAndBack() {
        assertThat(OutcomeCorrection.check(request(ShipmentStatus.DELIVERED, List.of()),
                current(ShipmentStatus.DELIVERY_FAILED), VEHICLE, Set.of(), Set.of()).receivedAfter()).isEqualTo(3);
        OutcomeCorrection.Checked failed = OutcomeCorrection.check(request(ShipmentStatus.DELIVERY_FAILED, List.of()),
                current(ShipmentStatus.DELIVERED), VEHICLE, Set.of(), Set.of());
        assertThat(failed.receivedAfter()).isZero();
        assertThat(failed.cartonsChanged()).isFalse();
    }

    @Test
    @DisplayName("the cartons of a delivery with exceptions corrected: one carton more received")
    void cartonByCarton() {
        List<DeliveryRecording.Carton> before = twoReceivedOneMissing();
        List<DeliveryRecording.Carton> after = List.of(before.get(0), before.get(1),
                carton(C, DeliveryRecording.CartonOutcome.REFUSED, DeliveryRecording.RefusalReason.WRONG_ITEM, true));
        // all received but one refused for a wrong item: no incident needed
        OutcomeCorrection.Checked checked = OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, after),
                new OutcomeCorrection.Current(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, states(before), true),
                VEHICLE, Set.of(C), Set.of());
        assertThat(checked.receivedBefore()).isEqualTo(2);
        assertThat(checked.receivedAfter()).isEqualTo(2);
        assertThat(checked.cartonsChanged()).isTrue();
    }

    @Test
    @DisplayName("a carton refused before for the same criterion keeps its photos: none needed again")
    void aRefusedCartonKeepsItsPhotos() {
        List<DeliveryRecording.Carton> before = List.of(carton(A, DeliveryRecording.CartonOutcome.RECEIVED, null,
                false), carton(B, DeliveryRecording.CartonOutcome.RECEIVED, null, false),
                carton(C, DeliveryRecording.CartonOutcome.REFUSED, DeliveryRecording.RefusalReason.WRONG_ITEM, true));
        List<DeliveryRecording.Carton> after = List.of(carton(A, DeliveryRecording.CartonOutcome.RECEIVED, null,
                false), carton(B, DeliveryRecording.CartonOutcome.MISSING, null, false),
                carton(C, DeliveryRecording.CartonOutcome.REFUSED, DeliveryRecording.RefusalReason.WRONG_ITEM, false));
        OutcomeCorrection.Checked checked = OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, after),
                new OutcomeCorrection.Current(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, states(before), true),
                VEHICLE, Set.of(B), Set.of());
        assertThat(checked.receivedAfter()).isEqualTo(1);
    }

    @ParameterizedTest(name = "{0} → {1}: nothing changed")
    @CsvSource({"DELIVERED,DELIVERED", "DELIVERY_FAILED,DELIVERY_FAILED"})
    void nothingChanged(ShipmentStatus from, ShipmentStatus to) {
        BusinessException refused = catchThrowableOfType(BusinessException.class,
                () -> OutcomeCorrection.check(request(to, List.of()), current(from), VEHICLE, Set.of(), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CORRECTION_NOTHING_CHANGED);
    }

    @Test
    @DisplayName("the same cartons of a delivery with exceptions again: nothing changed")
    void theSameCartonsAgain() {
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, twoReceivedOneMissing()),
                new OutcomeCorrection.Current(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS,
                        states(twoReceivedOneMissing()), true), VEHICLE, Set.of(C), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CORRECTION_NOTHING_CHANGED);
    }

    @ParameterizedTest(name = "{0}: no result to correct")
    @CsvSource({"RETURNED", "HANDED_OVER", "READY_TO_DISPATCH"})
    void notAllowed(ShipmentStatus status) {
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED, List.of()), current(status), VEHICLE, Set.of(), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CORRECTION_NOT_ALLOWED);
    }

    @Test
    @DisplayName("E17, q2: an order completed or closed - its results are no longer corrected")
    void orderCompleted() {
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERY_FAILED, List.of()),
                new OutcomeCorrection.Current(ShipmentStatus.DELIVERED, Map.of(), false), VEHICLE, Set.of(), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CORRECTION_ORDER_COMPLETED);
    }

    @Test
    @DisplayName("q2: a carton received back on a confirmed return receipt is never corrected to received")
    void aCartonBackInTheWarehouse() {
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED, List.of()), current(ShipmentStatus.DELIVERY_FAILED), VEHICLE,
                Set.of(), Set.of(B)));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CORRECTION_RETURNED_CARTON);
        assertThat(refused.details()).containsEntry("packageIds", List.of(B.toString()));
    }

    @Test
    @DisplayName("the new set covers every carton of the vehicle, once (as a record)")
    void everyCarton() {
        List<DeliveryRecording.Carton> two = twoReceivedOneMissing().subList(0, 2);
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, two), current(ShipmentStatus.DELIVERED), VEHICLE,
                Set.of(), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
    }

    @Test
    @DisplayName("BR-53: a carton corrected to missing needs a standing incident, or one recorded with it")
    void anIncidentIsRequired() {
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                request(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, twoReceivedOneMissing()),
                current(ShipmentStatus.DELIVERED), VEHICLE, Set.of(), Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_INCIDENT_REQUIRED);

        OutcomeCorrection.Request withIncident = new OutcomeCorrection.Request(
                ShipmentStatus.DELIVERED_WITH_EXCEPTIONS, "thiếu một thùng", FILES, null, null, null,
                twoReceivedOneMissing(), List.of(new DeliveryRecording.Incident(DeliveryRecording.IncidentType.LOST,
                        "rơi dọc đường", List.of(C), List.of())));
        assertThat(OutcomeCorrection.check(withIncident, current(ShipmentStatus.DELIVERED), VEHICLE, Set.of(),
                Set.of()).receivedAfter()).isEqualTo(2);
    }

    @Test
    @DisplayName("a reason and 1-5 files, always")
    void reasonAndFiles() {
        BusinessException noReason = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                new OutcomeCorrection.Request(ShipmentStatus.DELIVERED, " ", FILES, null, null, null, List.of(),
                        List.of()), current(ShipmentStatus.DELIVERY_FAILED), VEHICLE, Set.of(), Set.of()));
        assertThat(noReason.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        BusinessException noFile = catchThrowableOfType(BusinessException.class, () -> OutcomeCorrection.check(
                new OutcomeCorrection.Request(ShipmentStatus.DELIVERED, "sai", List.of(), null, null, null, List.of(),
                        List.of()), current(ShipmentStatus.DELIVERY_FAILED), VEHICLE, Set.of(), Set.of()));
        assertThat(noFile.errorCode()).isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
    }

    @Test
    @DisplayName("09 §5.1: every direction between the three results, a delivery with exceptions to itself; never "
            + "from RETURNED")
    void theDirections() {
        assertThat(ShipmentStatus.DELIVERED.correctableTo(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS)).isTrue();
        assertThat(ShipmentStatus.DELIVERY_FAILED.correctableTo(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS)).isTrue();
        assertThat(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS.correctableTo(ShipmentStatus.DELIVERED_WITH_EXCEPTIONS))
                .isTrue();
        assertThat(ShipmentStatus.DELIVERED.correctableTo(ShipmentStatus.DELIVERED)).isFalse();
        assertThat(ShipmentStatus.RETURNED.correctableTo(ShipmentStatus.DELIVERED)).isFalse();
        assertThat(ShipmentStatus.DELIVERED.correctableTo(ShipmentStatus.RETURNED)).isFalse();
    }
}
