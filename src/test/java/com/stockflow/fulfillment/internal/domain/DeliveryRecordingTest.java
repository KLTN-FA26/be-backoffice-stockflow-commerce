package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.Carton;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.CartonOutcome;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.Incident;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.IncidentType;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.RefusalReason;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.Request;
import com.stockflow.fulfillment.internal.domain.DeliveryRecording.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The rules of one delivery record (kltn-docs 09 §4.3 steps 1-5, 9; BR-28, BR-46, BR-50, BR-52, BR-53; delivery round
 * P5): the three results, every carton once, the photos, the incidents required, one record per shipment, the reasons of
 * before, the order of the milestones.
 */
class DeliveryRecordingTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID c = UUID.randomUUID();
    private final Set<UUID> vehicle = Set.of(a, b, c);

    private static List<UUID> files(int n) {
        return java.util.stream.Stream.generate(UUID::randomUUID).limit(n).toList();
    }

    private static Request delivered(List<UUID> pods) {
        return new Request(Result.DELIVERED, pods, "2 thùng móp vỏ", null, null, null, null, null);
    }

    private Carton received(UUID id) {
        return new Carton(id, CartonOutcome.RECEIVED, null, null, null);
    }

    private Carton refused(UUID id, RefusalReason why) {
        return new Carton(id, CartonOutcome.REFUSED, why, files(1), null);
    }

    private Carton missing(UUID id) {
        return new Carton(id, CartonOutcome.MISSING, null, null, null);
    }

    private Request exceptions(List<Carton> cartons, List<Incident> incidents) {
        return new Request(Result.DELIVERED_WITH_EXCEPTIONS, files(1), null, null, null, null, cartons, incidents);
    }

    private static ErrorCode refusal(Executable call) {
        return assertThrows(BusinessException.class, call).errorCode();
    }

    // ---- the three results ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("DELIVERED: 1-5 proofs of delivery, nothing per carton")
    void delivered() {
        assertThat(DeliveryRecording.check(delivered(files(1)), vehicle, Set.of()))
                .isEqualTo(new DeliveryRecording.Counts(0, 0, 0));
        assertThat(DeliveryRecording.check(delivered(files(5)), vehicle, Set.of())).isNotNull();
        assertThat(refusal(() -> DeliveryRecording.check(delivered(List.of()), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        assertThat(refusal(() -> DeliveryRecording.check(delivered(files(6)), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        Request withCartons = new Request(Result.DELIVERED, files(1), null, null, null, null, List.of(received(a)),
                null);
        assertThat(refusal(() -> DeliveryRecording.check(withCartons, vehicle, Set.of())))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("DELIVERED_WITH_EXCEPTIONS: every carton once, one received and one refused or missing, proofs")
    void deliveredWithExceptions() {
        Request request = exceptions(List.of(received(a), refused(b, RefusalReason.WRONG_ITEM), received(c)), null);
        assertThat(DeliveryRecording.check(request, vehicle, Set.of())).isEqualTo(new DeliveryRecording.Counts(2, 1, 0));
    }

    @Test
    @DisplayName("every carton on the vehicle, once and only those: DELIVERY_CARTONS_INCOMPLETE names the rest")
    void cartonsCovered() {
        BusinessException short1 = assertThrows(BusinessException.class, () -> DeliveryRecording.check(
                exceptions(List.of(received(a), refused(b, RefusalReason.WRONG_ITEM)), null), vehicle, Set.of()));
        assertThat(short1.errorCode()).isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
        assertThat(short1.details().get("missingPackageIds")).isEqualTo(List.of(c.toString()));

        UUID stranger = UUID.randomUUID();
        BusinessException extra = assertThrows(BusinessException.class, () -> DeliveryRecording.check(exceptions(
                List.of(received(a), refused(b, RefusalReason.WRONG_ITEM), received(c), received(stranger)), null),
                vehicle, Set.of()));
        assertThat(extra.details().get("unknownPackageIds")).isEqualTo(List.of(stranger.toString()));

        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(received(a), received(a),
                refused(b, RefusalReason.WRONG_ITEM), received(c)), null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
    }

    @Test
    @DisplayName("an exception has a received carton and a refused or missing one; every carton refused is FAILED")
    void exceptionShape() {
        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(received(a), received(b), received(c)),
                null), vehicle, Set.of()))).isEqualTo(ErrorCode.DELIVERY_EXCEPTION_SHAPE);
        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(refused(a, RefusalReason.WRONG_ITEM),
                refused(b, RefusalReason.WRONG_ITEM), refused(c, RefusalReason.WRONG_ITEM)), null), vehicle,
                Set.of()))).isEqualTo(ErrorCode.DELIVERY_EXCEPTION_SHAPE);
    }

    @Test
    @DisplayName("FAILED: a reason of today, 1-5 photos, OTHER with a note, no proof of delivery, no reservation")
    void failed() {
        Request absent = new Request(Result.FAILED, null, null, DeliveryFailureReason.CUSTOMER_ABSENT, null, files(2),
                null, null);
        assertThat(DeliveryRecording.check(absent, vehicle, Set.of())).isEqualTo(new DeliveryRecording.Counts(0, 0, 0));
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, null, null,
                DeliveryFailureReason.CUSTOMER_ABSENT, null, List.of(), null, null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, null, null,
                DeliveryFailureReason.OTHER, null, files(1), null, null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(DeliveryRecording.check(new Request(Result.FAILED, null, null, DeliveryFailureReason.OTHER,
                "tới trễ giờ hẹn", files(1), null, null), vehicle, Set.of())).isNotNull();
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, files(1), null,
                DeliveryFailureReason.VEHICLE_ISSUE, null, files(1), null, null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, null, null, null, null, files(1),
                null, null), vehicle, Set.of()))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, null, "bảo lưu",
                DeliveryFailureReason.WRONG_ADDRESS, null, files(1), null, null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("FAILED / REFUSED: every carton refused, each with its criterion and photo")
    void refusedWhole() {
        Request whole = new Request(Result.FAILED, null, null, DeliveryFailureReason.REFUSED, null, files(1),
                List.of(refused(a, RefusalReason.WRONG_ITEM), refused(b, RefusalReason.WRONG_ITEM),
                        refused(c, RefusalReason.WRONG_ITEM)), null);
        assertThat(DeliveryRecording.check(whole, vehicle, Set.of())).isEqualTo(new DeliveryRecording.Counts(0, 3, 0));
        Request oneReceived = new Request(Result.FAILED, null, null, DeliveryFailureReason.REFUSED, null, files(1),
                List.of(refused(a, RefusalReason.WRONG_ITEM), refused(b, RefusalReason.WRONG_ITEM), received(c)), null);
        assertThat(refusal(() -> DeliveryRecording.check(oneReceived, vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_EXCEPTION_SHAPE);
        Request noCartons = new Request(Result.FAILED, null, null, DeliveryFailureReason.REFUSED, null, files(1),
                null, null);
        assertThat(refusal(() -> DeliveryRecording.check(noCartons, vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
        Request cartonsOnAbsence = new Request(Result.FAILED, null, null, DeliveryFailureReason.CUSTOMER_ABSENT, null,
                files(1), List.of(refused(a, RefusalReason.WRONG_ITEM)), null);
        assertThat(refusal(() -> DeliveryRecording.check(cartonsOnAbsence, vehicle, Set.of())))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    // ---- photos and incidents ------------------------------------------------------------------------------------

    @Test
    @DisplayName("a refused carton has its criterion and 1-5 photos; no other carton has photos (BR-52)")
    void cartonPhotos() {
        Carton noPhoto = new Carton(b, CartonOutcome.REFUSED, RefusalReason.WRONG_ITEM, List.of(), null);
        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(received(a), noPhoto, received(c)), null),
                vehicle, Set.of()))).isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        Carton noReason = new Carton(b, CartonOutcome.REFUSED, null, files(1), null);
        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(received(a), noReason, received(c)), null),
                vehicle, Set.of()))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        Carton receivedWithPhoto = new Carton(a, CartonOutcome.RECEIVED, null, files(1), null);
        assertThat(refusal(() -> DeliveryRecording.check(exceptions(List.of(receivedWithPhoto,
                refused(b, RefusalReason.WRONG_ITEM), received(c)), null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
    }

    @Test
    @DisplayName("an upload is named once in the whole record")
    void uploadsOnce() {
        UUID same = UUID.randomUUID();
        Request twice = new Request(Result.DELIVERED_WITH_EXCEPTIONS, List.of(same), null, null, null, null,
                List.of(received(a), new Carton(b, CartonOutcome.REFUSED, RefusalReason.WRONG_ITEM, List.of(same),
                        null), received(c)), null);
        assertThat(refusal(() -> DeliveryRecording.check(twice, vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
    }

    @Test
    @DisplayName("BR-53: a missing carton, or one refused wet / torn / crushed, is in a transport incident")
    void incidentsRequired() {
        Request uncovered = exceptions(List.of(received(a), missing(b), refused(c, RefusalReason.WET)), null);
        BusinessException refused = assertThrows(BusinessException.class,
                () -> DeliveryRecording.check(uncovered, vehicle, Set.of()));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_INCIDENT_REQUIRED);
        assertThat(refused.details().get("packageIds")).isEqualTo(List.of(b.toString(), c.toString()));

        Request covered = exceptions(List.of(received(a), missing(b), refused(c, RefusalReason.WET)),
                List.of(new Incident(IncidentType.LOST, "rơi dọc đường", List.of(b), null),
                        new Incident(IncidentType.DAMAGED, "mưa ướt", List.of(c), files(1))));
        assertThat(DeliveryRecording.check(covered, vehicle, Set.of())).isEqualTo(new DeliveryRecording.Counts(1, 1, 1));

        Request standing = exceptions(List.of(received(a), missing(b), received(c)), null);
        assertThat(DeliveryRecording.check(standing, vehicle, Set.of(b))).isNotNull();

        Request wrongItem = exceptions(List.of(received(a), refused(b, RefusalReason.WRONG_ITEM), received(c)), null);
        assertThat(DeliveryRecording.check(wrongItem, vehicle, Set.of())).isNotNull();
    }

    @Test
    @DisplayName("an incident names cartons of the vehicle only, a type and a cause")
    void incidentFields() {
        UUID stranger = UUID.randomUUID();
        Request outside = exceptions(List.of(received(a), missing(b), received(c)),
                List.of(new Incident(IncidentType.LOST, "mất", List.of(b, stranger), null)));
        assertThat(refusal(() -> DeliveryRecording.check(outside, vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
        Request noCause = exceptions(List.of(received(a), missing(b), received(c)),
                List.of(new Incident(IncidentType.LOST, " ", List.of(b), null)));
        assertThat(refusal(() -> DeliveryRecording.check(noCause, vehicle, Set.of())))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("an incident on its own: cartons of the trip, a cause, at most 5 photos")
    void incidentOnItsOwn() {
        DeliveryRecording.checkIncident(new Incident(IncidentType.DAMAGED, "xe xóc", List.of(a), files(5)), vehicle);
        assertThat(refusal(() -> DeliveryRecording.checkIncident(new Incident(IncidentType.DAMAGED, "xe xóc",
                List.of(UUID.randomUUID()), null), vehicle))).isEqualTo(ErrorCode.DELIVERY_CARTONS_INCOMPLETE);
        assertThat(refusal(() -> DeliveryRecording.checkIncident(new Incident(IncidentType.DAMAGED, "xe xóc",
                List.of(a), files(6)), vehicle))).isEqualTo(ErrorCode.DELIVERY_FILES_INVALID);
        assertThat(refusal(() -> DeliveryRecording.checkIncident(new Incident(null, "xe xóc", List.of(a), null),
                vehicle))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> DeliveryRecording.checkIncident(new Incident(IncidentType.OTHER, "x", List.of(),
                null), vehicle))).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    // ---- reasons of before ---------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"LOST", "DAMAGED", "LATE", "lost"})
    @DisplayName("LOST, DAMAGED and LATE are reasons of before (GT-1, GT-2)")
    void retiredReasons(String raw) {
        assertThat(refusal(() -> DeliveryRecording.failureReason(raw))).isEqualTo(ErrorCode.DELIVERY_REASON_RETIRED);
        assertThat(refusal(() -> DeliveryRecording.check(new Request(Result.FAILED, null, null,
                DeliveryFailureReason.LOST, null, files(1), null, null), vehicle, Set.of())))
                .isEqualTo(ErrorCode.DELIVERY_REASON_RETIRED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER_ABSENT", "REFUSED", "WRONG_ADDRESS", "VEHICLE_ISSUE", "OTHER"})
    @DisplayName("the reasons of today are read")
    void reasonsOfToday(String raw) {
        assertThat(DeliveryRecording.failureReason(raw)).isEqualTo(DeliveryFailureReason.valueOf(raw));
        assertThat(DeliveryRecording.failureReason(null)).isNull();
        assertThat(refusal(() -> DeliveryRecording.failureReason("ELSEWHERE"))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> DeliveryRecording.result("PARTIAL"))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> DeliveryRecording.refusalReason("CUSTOMER_OTHER")))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    // ---- the trip, the shipment, once ----------------------------------------------------------------------------

    private static DeliveryRecording.Stop stop(LoadStatus load, boolean departed, ShipmentStatus shipment,
                                               boolean onTrip, boolean arrived) {
        return new DeliveryRecording.Stop("SFC-HCM-261211-001-4", load, departed, "SO-1-S1", shipment, onTrip,
                arrived);
    }

    @Test
    @DisplayName("the driver records after DEPARTED and ARRIVED, while the trip is out and the shipment HANDED_OVER")
    void milestonesFirst() {
        DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, true, ShipmentStatus.HANDED_OVER, true, true),
                true);
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.COMPLETED, true,
                ShipmentStatus.HANDED_OVER, true, true), true)))
                .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED);
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, false,
                ShipmentStatus.HANDED_OVER, true, false), true))).isEqualTo(ErrorCode.TRIP_NOT_DEPARTED);
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, true,
                ShipmentStatus.HANDED_OVER, false, true), true))).isEqualTo(ErrorCode.SHIPMENT_NOT_ON_TRIP);
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, true,
                ShipmentStatus.HANDED_OVER, true, false), true))).isEqualTo(ErrorCode.SHIPMENT_NOT_ARRIVED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELIVERED", "DELIVERED_WITH_EXCEPTIONS", "DELIVERY_FAILED", "RETURNED"})
    @DisplayName("one record per shipment (q2): a shipment with its outcome is SHIPMENT_ALREADY_SETTLED")
    void once(String status) {
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, true,
                ShipmentStatus.valueOf(status), true, true), true))).isEqualTo(ErrorCode.SHIPMENT_ALREADY_SETTLED);
    }

    @Test
    @DisplayName("on behalf (GT-16): the milestones are entered with the record, so they are not asked first")
    void onBehalf() {
        DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, false, ShipmentStatus.HANDED_OVER, true, false),
                false);
        assertThat(refusal(() -> DeliveryRecording.requireRecordable(stop(LoadStatus.DISPATCHED, false,
                ShipmentStatus.READY_TO_DISPATCH, true, false), false))).isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT);
    }
}
