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
    @DisplayName("A7: the handover opens the fee item for the fee with its VAT; a fee of 0 opens none")
    void theHandoverCarriesTheFeeItem() {
        var charged = open(batch);
        charged.redeliver(ownTrip(500_000, 40_000), DeliveryFailureReason.WRONG_ADDRESS, "note", SALES, DECIDED);
        charged.release(SALES, DECIDED.plusSeconds(60));
        UUID item = UUID.randomUUID();
        assertThatThrownBy(() -> charged.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120),
                new BigDecimal("500000"), item)).as("the gross, not the net").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> charged.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120), null, null))
                .as("a fee above 0 is charged").isInstanceOf(IllegalArgumentException.class);
        UUID shipment = UUID.randomUUID();
        charged.redelivered(shipment, SALES, DECIDED.plusSeconds(120), new BigDecimal("540000"), item);
        assertThat(charged.status()).isEqualTo(DeliveryFailureCase.Status.REDELIVERED);
        assertThat(charged.failedTripFee()).isEqualByComparingTo("540000");
        assertThat(charged.feeInstallmentId()).isEqualTo(item);
        assertThat(charged.redeliveryShipmentId()).isEqualTo(shipment);

        var free = open(batch);
        free.redeliver(ownTrip(0, 0), DeliveryFailureReason.REFUSED, "note", SALES, DECIDED);
        free.release(SALES, DECIDED.plusSeconds(60));
        assertThatThrownBy(() -> free.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120),
                BigDecimal.ONE, UUID.randomUUID())).isInstanceOf(IllegalArgumentException.class);
        free.redelivered(UUID.randomUUID(), SALES, DECIDED.plusSeconds(120), null, null);
        assertThat(free.failedTripFee()).isNull();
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
