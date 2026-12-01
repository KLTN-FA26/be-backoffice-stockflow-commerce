package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WF-05 redelivery spec PR 2 (R2a, R2b, G10, A7): Sales decide to deliver again with a mode, the cause they found and a
 * fee they entered; the fee item is opened only when the goods are handed over again. The same rules are
 * {@code ck_delivery_failure_case_redelivery_decision} and {@code ck_delivery_failure_case_fee}.
 */
class DeliveryFailureCaseRedeliveryTest {

    private static final UUID SALES = UUID.randomUUID();
    private static final Instant DECIDED = Instant.parse("2026-12-02T03:00:00Z");
    private final UUID line = UUID.randomUUID();
    private final UUID batch = UUID.randomUUID();
    private final UUID nextBatch = UUID.randomUUID();

    private DeliveryFailureCase open(UUID ofBatch) {
        return DeliveryFailureCase.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), ofBatch,
                UUID.randomUUID(), "RR-1", UUID.randomUUID(), DeliveryFailureReason.OTHER, null, Map.of(line, 4),
                List.of(), Instant.parse("2026-12-01T03:00:00Z"));
    }

    private static DeliveryFailureCase.Redelivery ownTrip(long net, long tax) {
        return new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null, BigDecimal.valueOf(net),
                new BigDecimal("8.00"), BigDecimal.valueOf(tax), null, null);
    }

    @Test
    @DisplayName("R2a: a fee for a customer's cause - REDELIVERY with the cause, the mode and the fee; nothing charged yet")
    void aRedeliveryRecordsTheDecisionAndChargesNothingYet() {
        var failure = open(batch);

        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "Customer will take it on Friday",
                SALES, DECIDED);

        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERY);
        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.REFUSED);
        assertThat(failure.failureReason()).as("the carrier's word stays").isEqualTo(DeliveryFailureReason.OTHER);
        assertThat(failure.redeliveryMode()).isEqualTo(RedeliveryMode.OWN_TRIP);
        assertThat(failure.redelivery().feeGross()).isEqualByComparingTo("540000");
        assertThat(failure.failedTripFee()).as("A7: opened at the handover").isNull();
        assertThat(failure.feeInstallmentId()).isNull();
        assertThat(failure.carrierClaim()).isFalse();
        assertThat(failure.chargeable()).isTrue();
    }

    @Test
    @DisplayName("G10: a fee above 0 needs a cause of the customer's; 0 is allowed for any cause")
    void aFeeNeedsACustomerCause() {
        var failure = open(batch);

        assertThatThrownBy(() -> failure.redeliver(ownTrip(200_000, 16_000), DeliveryFailureReason.OTHER, "note",
                SALES, DECIDED)).isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("redeliveryFee");
                });
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);

        failure.redeliver(ownTrip(0, 0), DeliveryFailureReason.DAMAGED, "Our fault, free", SALES, DECIDED);
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERY);
        assertThat(failure.redelivery().charges()).isFalse();
    }

    @Test
    @DisplayName("r2: the cause is required; a decided case is not decided again")
    void aCauseIsRequiredAndADecisionIsMadeOnce() {
        var failure = open(batch);

        assertThatThrownBy(() -> failure.redeliver(ownTrip(0, 0), null, "note", SALES, DECIDED))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("cause"));
        failure.redeliver(ownTrip(0, 0), DeliveryFailureReason.CUSTOMER_ABSENT, "note", SALES, DECIDED);
        assertThatThrownBy(() -> failure.redeliver(ownTrip(0, 0), DeliveryFailureReason.CUSTOMER_ABSENT, "again",
                SALES, DECIDED)).isInstanceOfSatisfying(BusinessException.class, e ->
                assertThat(e.errorCode()).isEqualTo(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION));
    }

    @Test
    @DisplayName("R2b: with the next batch names a later batch, on a case that carried a batch")
    void withTheNextBatchNamesALaterBatch() {
        var terms = new DeliveryFailureCase.Redelivery(RedeliveryMode.WITH_NEXT_BATCH, nextBatch, BigDecimal.ZERO,
                new BigDecimal("8.00"), BigDecimal.ZERO, null, null);

        assertThatThrownBy(() -> open(null).redeliver(terms, DeliveryFailureReason.REFUSED, "note", SALES, DECIDED))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> new DeliveryFailureCase.Redelivery(RedeliveryMode.WITH_NEXT_BATCH, null,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, nextBatch,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        var failure = open(batch);
        failure.redeliver(terms, DeliveryFailureReason.REFUSED, "note", SALES, DECIDED);
        assertThat(failure.redelivery().travelsWithBatchId()).isEqualTo(nextBatch);
    }

    @Test
    @DisplayName("Fee shapes: whole, not negative; a fee of 0 carries no VAT; a suggested amount needs its suggestion")
    void feeShapes() {
        assertThatThrownBy(() -> ownTrip(-1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null,
                new BigDecimal("10.5"), BigDecimal.TEN, BigDecimal.ONE, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ownTrip(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryFailureCase.Redelivery(RedeliveryMode.OWN_TRIP, null, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.ZERO, null, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Owner decision 6c: the handover charges nothing; the trip's outcome charges the fee with its VAT, once")
    void theOutcomeCarriesTheFeeItem() {
        var charged = open(batch);
        charged.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.WRONG_ADDRESS, "note", SALES, DECIDED);
        charged.release(SALES, DECIDED.plusSeconds(60));
        UUID shipment = UUID.randomUUID();
        charged.redelivered(shipment, SALES, DECIDED.plusSeconds(120));
        assertThat(charged.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERED);
        assertThat(charged.failedTripFee()).as("nothing at the handover").isNull();
        assertThat(charged.redeliveryFeePending()).isTrue();
        assertThat(charged.redeliveryShipmentId()).isEqualTo(shipment);
        UUID item = UUID.randomUUID();
        assertThatThrownBy(() -> charged.chargeRedeliveryFee(new BigDecimal("500000"), item))
                .as("the gross, not the net").isInstanceOf(IllegalArgumentException.class);
        charged.chargeRedeliveryFee(new BigDecimal("540000"), item);
        assertThat(charged.failedTripFee()).isEqualByComparingTo("540000");
        assertThat(charged.feeInstallmentId()).isEqualTo(item);
        assertThat(charged.redeliveryFeePending()).isFalse();
        assertThatThrownBy(() -> charged.chargeRedeliveryFee(new BigDecimal("540000"), item))
                .as("not twice in a row").isInstanceOf(IllegalStateException.class);
        assertThat(charged.feeState()).isEqualTo(DeliveryFailureCase.FeeState.CHARGED);

        var free = open(batch);
        free.redeliver(ownTrip(0, 0), DeliveryFailureReason.REFUSED, "note", SALES, DECIDED);
        free.release(SALES, DECIDED.plusSeconds(60));
        free.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120));
        assertThat(free.redeliveryFeePending()).as("a fee of 0 waits for nothing").isFalse();
        assertThat(free.failedTripFee()).isNull();
    }

    @Test
    @DisplayName("Round 3: the fee moves PENDING -> DROPPED -> CHARGED -> PENDING -> CHARGED as the facts change; "
            + "undoing a charge owes back what was paid, and that never falls")
    void theFeeFollowsTheFacts() {
        var failure = open(batch);
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.CUSTOMER_ABSENT, "note", SALES, DECIDED);
        failure.release(SALES, DECIDED.plusSeconds(60));
        failure.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120));
        failure.unchargeRedeliveryFee(DeliveryFailureCase.FeeState.DROPPED, BigDecimal.ZERO, DECIDED.plusSeconds(600));
        assertThat(failure.feeState()).isEqualTo(DeliveryFailureCase.FeeState.DROPPED);
        assertThat(failure.redeliveryFeeCancelledAt()).isEqualTo(DECIDED.plusSeconds(600));

        UUID first = UUID.randomUUID();
        failure.chargeRedeliveryFee(new BigDecimal("540000"), first);
        assertThat(failure.redeliveryFeeCancelledAt()).as("charged again").isNull();
        failure.unchargeRedeliveryFee(DeliveryFailureCase.FeeState.PENDING, new BigDecimal("100000"),
                DECIDED.plusSeconds(900));
        assertThat(failure.feeState()).isEqualTo(DeliveryFailureCase.FeeState.PENDING);
        assertThat(failure.failedTripFee()).isNull();
        assertThat(failure.feeInstallmentId()).isNull();
        assertThat(failure.feeRefundOwed()).isEqualByComparingTo("100000");

        failure.chargeRedeliveryFee(new BigDecimal("540000"), UUID.randomUUID());
        assertThat(failure.feeInstallmentId()).as("a new item").isNotEqualTo(first);
        assertThat(failure.feeRefundOwed()).isEqualByComparingTo("100000");
        assertThatThrownBy(() -> failure.unchargeRedeliveryFee(DeliveryFailureCase.FeeState.CHARGED, null,
                DECIDED)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Round 3 R3-4: goods released to ride with a batch that left without them go back to OPEN, cleared")
    void aMissedRideIsWithdrawn() {
        var failure = open(batch);
        failure.redeliver(new DeliveryFailureCase.Redelivery(RedeliveryMode.WITH_NEXT_BATCH, nextBatch,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, null, null), DeliveryFailureReason.REFUSED, "ride",
                SALES, DECIDED);
        assertThatThrownBy(() -> failure.missedTheRide(DECIDED)).as("not released")
                .isInstanceOf(IllegalStateException.class);
        failure.release(SALES, DECIDED.plusSeconds(60));
        failure.missedTheRide(DECIDED.plusSeconds(600));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.withdrawnReason()).isEqualTo(DeliveryFailureCase.WithdrawnReason.MISSED_RIDE);
        assertThat(failure.withdrawnAt()).isEqualTo(DECIDED.plusSeconds(600));
        assertThat(failure.releasedAt()).isNull();
        assertThat(failure.redelivery()).isNull();
        assertThat(failure.feeState()).isNull();
        assertThat(failure.replyPeriodFrom()).as("round 5 R5-4: the answer period restarts at the missed ride")
                .isEqualTo(DECIDED.plusSeconds(600));

        // Round 6 m6-1: Sales decide again and withdraw that decision - the restart stands.
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "own trip", SALES,
                DECIDED.plusSeconds(700));
        failure.withdrawRedelivery(DECIDED.plusSeconds(800));
        assertThat(failure.withdrawnReason()).isEqualTo(DeliveryFailureCase.WithdrawnReason.SALES);
        assertThat(failure.replyPeriodFrom()).isEqualTo(DECIDED.plusSeconds(600));
        assertThat(failure.lastMissedRideAt()).isEqualTo(DECIDED.plusSeconds(600));
    }

    @Test
    @DisplayName("Round 5 R5-4: only a missed ride restarts the answer period; Sales withdrawing does not (round 2 N5)")
    void onlyAMissedRideRestartsTheAnswerPeriod() {
        var failure = open(batch);
        Instant received = failure.goodsBackAt();
        assertThat(failure.replyPeriodFrom()).isEqualTo(received);
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "deliver", SALES, DECIDED);
        failure.withdrawRedelivery(DECIDED.plusSeconds(30));
        assertThat(failure.replyPeriodFrom()).isEqualTo(received);
    }

    @Test
    @DisplayName("Owner decision 1: a decision not released is withdrawn back to OPEN, cleared; a released one is not")
    void aDecisionNotReleasedIsWithdrawn() {
        var failure = open(batch);
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "deliver", SALES, DECIDED);
        failure.withdrawRedelivery(DECIDED.plusSeconds(30));
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
        assertThat(failure.redelivery()).isNull();
        assertThat(failure.decidedCause()).isNull();
        assertThat(failure.decidedAt()).isNull();
        assertThat(failure.withdrawnReason()).isEqualTo(DeliveryFailureCase.WithdrawnReason.SALES);
        assertThatThrownBy(() -> failure.withdrawRedelivery(DECIDED)).isInstanceOf(BusinessException.class);

        failure.redeliver(ownTrip(0, 0), DeliveryFailureReason.OTHER, "again", SALES, DECIDED.plusSeconds(60));
        failure.release(SALES, DECIDED.plusSeconds(120));
        assertThatThrownBy(() -> failure.withdrawRedelivery(DECIDED)).as("released: terminate it instead")
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("Round 5 R5-2/R5-3: a charge undone owes back what was paid; charged again on a new item it is still "
            + "owed; a refund is recorded for the whole figure only, and a void owes it again")
    void aRefundOwedStaysOwedUntilRecorded() {
        var failure = open(batch);
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "note", SALES, DECIDED);
        failure.release(SALES, DECIDED.plusSeconds(60));
        failure.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120));
        UUID item = UUID.randomUUID();
        failure.chargeRedeliveryFee(new BigDecimal("540000"), item);
        failure.unchargeRedeliveryFee(DeliveryFailureCase.FeeState.DROPPED, new BigDecimal("540000"), DECIDED);
        assertThat(failure.cancelledFeeItemId()).isEqualTo(item);
        assertThat(failure.feeRefundOwed()).isEqualByComparingTo("540000");

        UUID second = UUID.randomUUID();
        failure.chargeRedeliveryFee(new BigDecimal("540000"), second);
        assertThat(failure.feeInstallmentId()).as("a new item").isEqualTo(second);
        assertThat(failure.feeRefundOwed()).as("never credited: still owed back").isEqualByComparingTo("540000");

        assertThatThrownBy(() -> failure.recordFeeRefund(new BigDecimal("100000"))).as("the whole figure only")
                .isInstanceOf(BusinessException.class);
        failure.recordFeeRefund(new BigDecimal("540000"));
        assertThat(failure.feeRefundOwed()).isEqualByComparingTo("0");
        assertThatThrownBy(() -> failure.recordFeeRefund(new BigDecimal("540000"))).as("never twice")
                .isInstanceOf(BusinessException.class);

        failure.voidFeeRefund(new BigDecimal("540000"));
        assertThat(failure.feeRefundOwed()).as("a refund voided is owed again").isEqualByComparingTo("540000");
        assertThatThrownBy(() -> failure.voidFeeRefund(BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A decision withdrawn before the handover charges nothing and keeps the decision on record")
    void aWithdrawnRedeliveryChargesNothing() {
        var failure = open(batch);
        failure.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.REFUSED, "deliver", SALES, DECIDED);

        failure.cancel("Customer cancelled after all", null, SALES, DECIDED.plusSeconds(60));

        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.REFUSED);
        assertThat(failure.redelivery()).isNotNull();
        assertThat(failure.failedTripFee()).isNull();
    }
}
