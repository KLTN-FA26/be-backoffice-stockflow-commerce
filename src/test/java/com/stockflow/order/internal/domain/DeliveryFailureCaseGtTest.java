package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.CUSTOMER;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.SELLER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7a (17 §5.7; GT-1 ... GT-9, GT-30): a delivery failure case of the GT design - opened at the failure, decided by
 * whose fault and one of five directions, the answer period never reset, a redelivery that fails again bringing the same
 * case back. {@code ck_delivery_failure_case_gt} and {@code check_delivery_failure_case} say it again.
 */
class DeliveryFailureCaseGtTest {

    private static final UUID SALES = UUID.randomUUID();
    private static final Instant FAILED = Instant.parse("2026-12-10T03:00:00Z");
    private static final LocalDate FIRST = LocalDate.of(2026, 12, 10);
    private static final LocalDate DUE = LocalDate.of(2026, 12, 17);
    private final UUID shipment = UUID.randomUUID();
    private final UUID line = UUID.randomUUID();
    private final UUID batch = UUID.randomUUID();

    private DeliveryFailureCase opened() {
        return DeliveryFailureCase.openOnFailure(UUID.randomUUID(), UUID.randomUUID(), shipment, batch,
                UUID.randomUUID(), DeliveryFailureReason.CUSTOMER_ABSENT, null, Map.of(line, 4), FAILED, FIRST, DUE);
    }

    private static DeliveryFailureDecision decision(DeliveryFailureCase failure, DeliveryFailureDecision.Kind kind,
                                                    DeliveryFailureDecision.FaultGroup fault,
                                                    DeliveryFailureCase.TerminationBasis basis, Instant at) {
        return new DeliveryFailureDecision(UUID.randomUUID(), failure.nextDecisionSeq(), kind, fault, "basis", basis,
                null, null, null, null, BigDecimal.ZERO, null, BigDecimal.ZERO, null, null, SALES, at, false, null,
                null, null);
    }

    private static DeliveryFailureCase.Redelivery ownTrip() {
        return new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null, BigDecimal.ZERO,
                new BigDecimal("8.00"), BigDecimal.ZERO);
    }

    private static DeliveryFailureCase goodsBack(DeliveryFailureCase failure) {
        failure.attachReceipt(UUID.randomUUID(), "RR-1", failure.warehouseId(), FAILED.plusSeconds(86_400));
        return failure;
    }

    @Test
    @DisplayName("GT-2, GT-4: opened at the failure - OPEN, not legacy, goods not back, the period from the first failure")
    void opensAtTheFailure() {
        var failure = opened();
        assertThat(failure.legacy()).isFalse();
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.goodsBack()).isFalse();
        assertThat(failure.undecided()).isTrue();
        assertThat(failure.firstFailedOn()).isEqualTo(FIRST);
        assertThat(failure.replyDueOn()).isEqualTo(DUE);
        assertThat(failure.failedShipmentId()).isEqualTo(shipment);
        assertThat(failure.overdue(DUE)).as("the last day is still in time").isFalse();
        assertThat(failure.overdue(DUE.plusDays(1))).isTrue();
    }

    @Test
    @DisplayName("GT-3: a redelivery waits for the goods back")
    void aRedeliveryWaitsForTheGoods() {
        var failure = opened();
        assertThatThrownBy(() -> failure.decideRedelivery(decision(failure,
                DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, CUSTOMER, null, FAILED), ownTrip()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_GOODS_NOT_RECEIVED);
    }

    @Test
    @DisplayName("GT-6: a hold for the customer before the goods are back, withdrawn at any time back to OPEN")
    void holdAndWithdraw() {
        var failure = opened();
        var hold = decision(failure, DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER, CUSTOMER, null, FAILED);
        failure.decideHold(hold);
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.AWAITING_CUSTOMER);
        assertThat(failure.faultGroup()).isEqualTo(CUSTOMER);
        assertThat(failure.overdue(DUE.plusDays(30))).as("no deadline while waiting for the customer").isFalse();
        assertThat(failure.wantsGoodsHeld()).isTrue();

        failure.withdrawDecision(hold.id(), "customer answered", SALES, FAILED.plusSeconds(60));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.decisions()).singleElement().satisfies(d -> assertThat(d.inForce()).isFalse());
        assertThat(failure.decidedAt()).isNull();
    }

    @Test
    @DisplayName("GT-6, GT-7: a seller's fault neither holds nor terminates")
    void aSellersFault() {
        var failure = goodsBack(opened());
        assertThatThrownBy(() -> failure.decideHold(decision(failure, DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER,
                SELLER, null, FAILED))).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_DECISION_NOT_ALLOWED);
    }

    @Test
    @DisplayName("GT-7: NOTICE only after the answer period; AGREED at any time")
    void noticeAfterThePeriod() {
        var failure = opened();
        assertThatThrownBy(() -> failure.recordTermination(decision(failure, DeliveryFailureDecision.Kind.TERMINATE,
                CUSTOMER, DeliveryFailureCase.TerminationBasis.NOTICE, Instant.parse("2026-12-17T10:00:00Z"))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_NOTICE_TOO_EARLY);
        failure.recordTermination(decision(failure, DeliveryFailureDecision.Kind.TERMINATE, CUSTOMER,
                DeliveryFailureCase.TerminationBasis.NOTICE, Instant.parse("2026-12-18T02:00:00Z")));
        failure.cancel("ended by notice", null, DeliveryFailureCase.TerminationBasis.NOTICE, SALES,
                Instant.parse("2026-12-18T02:00:00Z"));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.closedReason()).isEqualTo(DeliveryFailureCase.ClosedReason.TERMINATED);
        assertThat(failure.decidedCause()).as("a GT case records no D58 cause").isNull();
    }

    @Test
    @DisplayName("A redelivery is withdrawn before its release only")
    void withdrawnBeforeTheReleaseOnly() {
        var failure = goodsBack(opened());
        var redeliver = decision(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, SELLER, null, FAILED);
        failure.decideRedelivery(redeliver, ownTrip());
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERY);
        failure.release(UUID.randomUUID(), FAILED.plusSeconds(3600));
        assertThatThrownBy(() -> failure.withdrawDecision(redeliver.id(), "too late", SALES, FAILED))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_ALREADY_RELEASED);
    }

    @Test
    @DisplayName("Handed over again the case waits for that trip; delivered, it is REDELIVERED")
    void redeliveredAtTheOutcomeNotAtTheHandover() {
        var failure = goodsBack(opened());
        failure.decideRedelivery(decision(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, CUSTOMER, null,
                FAILED), ownTrip());
        failure.release(UUID.randomUUID(), FAILED.plusSeconds(3600));
        UUID trip = UUID.randomUUID();
        failure.handedOverAgain(trip);
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERY);
        assertThat(failure.decisions().getLast().redeliveryShipmentId()).isEqualTo(trip);
        failure.redeliveryArrived(SALES, FAILED.plusSeconds(7200));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERED);
        assertThat(failure.closedReason()).isEqualTo(DeliveryFailureCase.ClosedReason.REDELIVERED);
        assertThat(failure.feeState()).as("no D58 fee lifecycle").isNull();
    }

    @Test
    @DisplayName("BR-56: the goods delivered again split over two vehicles - the second part leaves the case as the "
            + "first part's handover left it; the first part's result decides the case")
    void aRedeliverySplitOverTwoVehicles() {
        var failure = goodsBack(opened());
        failure.decideRedelivery(decision(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, CUSTOMER, null,
                FAILED), ownTrip());
        failure.release(UUID.randomUUID(), FAILED.plusSeconds(3600));
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        assertThat(failure.carriedOnAnotherVehicle(first)).as("nothing handed over yet").isFalse();
        failure.handedOverAgain(first);
        assertThat(failure.carriedOnAnotherVehicle(first)).as("the same part again").isFalse();
        assertThat(failure.carriedOnAnotherVehicle(second)).isTrue();
        assertThat(failure.redeliveryShipmentId()).isEqualTo(first);
        failure.redeliveryArrived(SALES, FAILED.plusSeconds(7200));
        assertThat(failure.carriedOnAnotherVehicle(second)).as("closed: no longer released").isFalse();
    }

    @Test
    @DisplayName("GT-30: a redelivery that fails again brings the same case back OPEN, the period not reset")
    void failedAgainReopensTheSameCase() {
        var failure = goodsBack(opened());
        failure.decideRedelivery(decision(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, CUSTOMER, null,
                FAILED), ownTrip());
        failure.release(UUID.randomUUID(), FAILED.plusSeconds(3600));
        UUID trip = UUID.randomUUID();
        failure.handedOverAgain(trip);

        failure.redeliveryFailedAgain(DeliveryFailureReason.REFUSED, null);

        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.failedShipmentId()).isEqualTo(trip);
        assertThat(failure.shipmentId()).as("still the case of the first failure").isEqualTo(shipment);
        assertThat(failure.goodsBack()).as("waits for the goods of the trip that failed").isFalse();
        assertThat(failure.awaitsReceiptOf(trip)).isTrue();
        assertThat(failure.awaitsReceiptOf(shipment)).isFalse();
        assertThat(failure.replyDueOn()).isEqualTo(DUE);
        assertThat(failure.releasedAt()).isNull();
        assertThat(failure.redeliveryShipmentId()).isNull();
        assertThat(failure.nextDecisionSeq()).isEqualTo(2);
        assertThat(failure.decisions().getFirst().redeliveryShipmentId()).isEqualTo(trip);
    }

    /** A redelivery decision of the customer's fault under the clause: it expects the Accountant's fee. */
    private static DeliveryFailureDecision expectingFee(DeliveryFailureCase failure, DeliveryFailureDecision.Kind kind,
                                                        UUID travelsWith) {
        return new DeliveryFailureDecision(UUID.randomUUID(), failure.nextDecisionSeq(), kind, CUSTOMER, "basis", null,
                travelsWith, null, null, null, BigDecimal.ZERO, null, BigDecimal.ZERO, null, null, SALES, FAILED, false,
                null, null, null, true, null, null);
    }

    @Test
    @DisplayName("Owner decision 18/12/2026: the fee the customer owes is the one the Accountant entered on the latest "
            + "redelivery decision - none before the entry, none for 0, none once Sales' withdrawal cancelled it (GT-44)")
    void owedRedeliveryFee() {
        UUID accountant = UUID.randomUUID();
        var failure = goodsBack(opened());
        var first = expectingFee(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, null);
        failure.decideRedelivery(first, ownTrip());
        assertThat(failure.owedRedeliveryFee()).as("expected, not entered yet").isEmpty();

        failure.enterFee(first.id(), new BigDecimal("300000"), new BigDecimal("8.00"), new BigDecimal("24000"),
                UUID.randomUUID(), accountant, FAILED.plusSeconds(60));
        assertThat(failure.owedRedeliveryFee()).hasValueSatisfying(d ->
                assertThat(d.feeGross()).isEqualByComparingTo("324000"));

        failure.withdrawDecision(first.id(), "customer asked for another day", SALES, FAILED.plusSeconds(120));
        assertThat(failure.owedRedeliveryFee()).as("cancelled with Sales' withdrawal").isEmpty();

        var second = expectingFee(failure, DeliveryFailureDecision.Kind.REDELIVER_SEPARATE, null);
        failure.decideRedelivery(second, ownTrip());
        failure.enterFee(second.id(), BigDecimal.ZERO, null, BigDecimal.ZERO, null, accountant,
                FAILED.plusSeconds(180));
        assertThat(failure.owedRedeliveryFee()).as("a fee of 0 is no fee").isEmpty();
    }

    @Test
    @DisplayName("A fee entered on a decision the system withdrew (its ride left without the goods) is still owed")
    void aMissedRideKeepsTheEnteredFee() {
        UUID next = UUID.randomUUID();
        var failure = goodsBack(opened());
        var ride = expectingFee(failure, DeliveryFailureDecision.Kind.REDELIVER_WITH_NEXT_BATCH, next);
        failure.decideRedelivery(ride, new DeliveryFailureCase.Redelivery(RedeliveryMode.WITH_NEXT_BATCH, next,
                BigDecimal.ZERO, new BigDecimal("8.00"), BigDecimal.ZERO));
        failure.enterFee(ride.id(), new BigDecimal("100000"), new BigDecimal("8.00"), new BigDecimal("8000"),
                UUID.randomUUID(), UUID.randomUUID(), FAILED.plusSeconds(60));
        failure.release(UUID.randomUUID(), FAILED.plusSeconds(3600));

        failure.missedTheRide(FAILED.plusSeconds(7200));

        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.owedRedeliveryFee()).hasValueSatisfying(d ->
                assertThat(d.feeGross()).isEqualByComparingTo("108000"));
    }

    @Test
    @DisplayName("A failure corrected away closes an undecided case OUTCOME_CORRECTED")
    void correctedAway() {
        var failure = opened();
        failure.closeAsCorrected("corrected", SALES, FAILED.plusSeconds(60));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.closedReason()).isEqualTo(DeliveryFailureCase.ClosedReason.OUTCOME_CORRECTED);
    }

    @Test
    @DisplayName("17 §4.6 step 20: a legacy case takes no GT decision")
    void aLegacyCaseIsReadOnly() {
        var legacy = DeliveryFailureCase.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), batch,
                UUID.randomUUID(), "RR-9", UUID.randomUUID(), DeliveryFailureReason.OTHER, null, Map.of(line, 4),
                List.of(), FAILED);
        assertThat(legacy.legacy()).isTrue();
        assertThat(legacy.owedRedeliveryFee()).as("a legacy case's fee is its own terms").isEmpty();
        assertThatThrownBy(() -> legacy.decideHold(decision(legacy, DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER,
                CUSTOMER, null, FAILED))).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION);
    }
}
