package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.CUSTOMER;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.SELLER;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.REDELIVER_NEW_ADDRESS;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.REDELIVER_SEPARATE;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.REDELIVER_WITH_NEXT_BATCH;
import static com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.TERMINATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7a (17 §4.15 step 64, GT-3, GT-6, GT-7): what Sales may decide on a delivery failure case, by whose fault it was,
 * whether the goods are back and whether a later batch may take them along. {@code ck_delivery_failure_decision_fault}
 * and the case's trigger say it again.
 */
class DeliveryFailureDecisionTest {

    @Test
    @DisplayName("GT-3: before the goods are back only a hold or a termination - for the customer's fault")
    void beforeTheGoodsAreBack() {
        assertThat(DeliveryFailureDecision.allowed(CUSTOMER, false, true))
                .containsExactlyInAnyOrder(HOLD_FOR_CUSTOMER, TERMINATE);
        assertThat(DeliveryFailureDecision.allowed(SELLER, false, true)).isEmpty();
    }

    @Test
    @DisplayName("q2: delivering separately is always offered once the goods are back; with the next batch only when one may ride")
    void separateAlwaysWithNextBatchWhenThereIsOne() {
        assertThat(DeliveryFailureDecision.allowed(CUSTOMER, true, false)).containsExactlyInAnyOrder(
                REDELIVER_SEPARATE, REDELIVER_NEW_ADDRESS, HOLD_FOR_CUSTOMER, TERMINATE);
        assertThat(DeliveryFailureDecision.allowed(CUSTOMER, true, true)).contains(REDELIVER_WITH_NEXT_BATCH);
    }

    @Test
    @DisplayName("GT-6, GT-7: a seller's fault is put right by delivering again - no hold, no termination")
    void aSellersFaultOnlyRedelivers() {
        assertThat(DeliveryFailureDecision.allowed(SELLER, true, true)).containsExactlyInAnyOrder(
                REDELIVER_SEPARATE, REDELIVER_WITH_NEXT_BATCH, REDELIVER_NEW_ADDRESS);
    }

    @Test
    @DisplayName("Not before the goods are back: GOODS_NOT_RECEIVED; any other refusal names what is allowed")
    void refusals() {
        assertThatThrownBy(() -> DeliveryFailureDecision.requireAllowed(REDELIVER_SEPARATE, CUSTOMER, false, false))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_GOODS_NOT_RECEIVED);
        assertThatThrownBy(() -> DeliveryFailureDecision.requireAllowed(TERMINATE, SELLER, true, false))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_DECISION_NOT_ALLOWED);
        assertThatThrownBy(() -> DeliveryFailureDecision.requireAllowed(REDELIVER_WITH_NEXT_BATCH, CUSTOMER, true,
                false)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_DECISION_NOT_ALLOWED);
    }

    @Test
    @DisplayName("How the warehouse carries a redelivery out: alone, or with the next batch")
    void modes() {
        assertThat(REDELIVER_SEPARATE.mode()).isEqualTo(RedeliveryMode.OWN_TRIP);
        assertThat(REDELIVER_NEW_ADDRESS.mode()).isEqualTo(RedeliveryMode.OWN_TRIP);
        assertThat(REDELIVER_WITH_NEXT_BATCH.mode()).isEqualTo(RedeliveryMode.WITH_NEXT_BATCH);
        assertThatThrownBy(HOLD_FOR_CUSTOMER::mode).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("A decision is withdrawn once; carried out once")
    void withdrawnAndCarriedOnce() {
        var decision = new DeliveryFailureDecision(UUID.randomUUID(), 1, REDELIVER_SEPARATE, CUSTOMER, "asked again",
                null, null, null, null, null, null, null, null, null, null, UUID.randomUUID(), Instant.now(), false,
                null, null, null);
        var carried = decision.carriedBy(UUID.randomUUID());
        assertThat(carried.redeliveryShipmentId()).isNotNull();
        assertThatThrownBy(() -> carried.carriedBy(UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
        var withdrawn = decision.withdrawn("customer cancelled", UUID.randomUUID(), Instant.now());
        assertThat(withdrawn.inForce()).isFalse();
        assertThatThrownBy(() -> withdrawn.withdrawn("again", UUID.randomUUID(), Instant.now()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("GT-44: a fee is cancelled by Sales' withdrawal, not by the system's (a missed ride) nor with no fee")
    void feeCancelledBySalesWithdrawal() {
        var charged = new DeliveryFailureDecision(UUID.randomUUID(), 1, REDELIVER_SEPARATE, CUSTOMER, "asked again",
                null, null, null, null, null, new java.math.BigDecimal("300000"), new java.math.BigDecimal("8.00"),
                new java.math.BigDecimal("24000"), UUID.randomUUID(), null, UUID.randomUUID(), Instant.now(), false,
                null, null, null);
        assertThat(charged.feeCancelled()).as("in force").isFalse();
        assertThat(charged.withdrawn("customer cancelled", UUID.randomUUID(), Instant.now()).feeCancelled()).isTrue();
        assertThat(charged.withdrawn("MISSED_RIDE", null, Instant.now()).feeCancelled())
                .as("the system's withdrawal keeps the fee").isFalse();
        var free = new DeliveryFailureDecision(UUID.randomUUID(), 1, REDELIVER_SEPARATE, CUSTOMER, "asked again",
                null, null, null, null, null, null, null, null, null, null, UUID.randomUUID(), Instant.now(), false,
                null, null, null);
        assertThat(free.withdrawn("customer cancelled", UUID.randomUUID(), Instant.now()).feeCancelled()).isFalse();
    }
    @Test
    @DisplayName("Owner decision 18/12/2026: a redelivery for the customer's fault under the clause expects a fee the "
            + "Accountant enters once (0 allowed); none is expected otherwise; a withdrawn decision takes none")
    void theAccountantEntersTheFeeOnce() {
        assertThat(DeliveryFailureDecision.expectsFee(REDELIVER_SEPARATE, CUSTOMER, true)).isTrue();
        assertThat(DeliveryFailureDecision.expectsFee(REDELIVER_SEPARATE, CUSTOMER, false)).isFalse();
        assertThat(DeliveryFailureDecision.expectsFee(REDELIVER_SEPARATE, DeliveryFailureDecision.FaultGroup.SELLER,
                true)).isFalse();
        assertThat(DeliveryFailureDecision.expectsFee(DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER, CUSTOMER, true))
                .isFalse();

        var pending = expecting(true);
        assertThat(pending.feePending()).isTrue();
        UUID accountant = UUID.randomUUID();
        Instant at = Instant.now();
        var entered = pending.feeEntered(new java.math.BigDecimal("300000"), new java.math.BigDecimal("8"),
                new java.math.BigDecimal("24000"), UUID.randomUUID(), accountant, at);
        assertThat(entered.feePending()).isFalse();
        assertThat(entered.feeEnteredBy()).isEqualTo(accountant);
        assertThat(entered.feeNet()).isEqualByComparingTo("300000");
        assertThat(code(() -> entered.feeEntered(java.math.BigDecimal.ONE, java.math.BigDecimal.TEN,
                java.math.BigDecimal.ZERO, null, accountant, at))).isEqualTo(ErrorCode.DELIVERY_FAILURE_FEE_ALREADY_ENTERED);

        var free = pending.feeEntered(java.math.BigDecimal.ZERO, null, null, null, accountant, at);
        assertThat(free.feeTaxRate()).isNull();
        assertThat(free.feeTax()).isEqualByComparingTo("0");
        assertThat(free.feePending()).isFalse();

        assertThat(code(() -> expecting(false).requireFeeOpen())).isEqualTo(ErrorCode.DELIVERY_FAILURE_FEE_NOT_EXPECTED);
        var withdrawn = pending.withdrawn("customer cancelled", UUID.randomUUID(), at);
        assertThat(withdrawn.feePending()).as("withdrawn before the entry: charges nothing").isFalse();
        assertThat(withdrawn.feeCancelled()).as("nothing to cancel").isFalse();
        assertThat(code(withdrawn::requireFeeOpen)).isEqualTo(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION);
        assertThatThrownBy(() -> new DeliveryFailureDecision(UUID.randomUUID(), 1, REDELIVER_SEPARATE, CUSTOMER, "b",
                null, null, null, null, null, new java.math.BigDecimal("5"), null, java.math.BigDecimal.ZERO, null,
                null, UUID.randomUUID(), at, false, null, null, null, true, null, null))
                .as("a fee above 0 is one the Accountant entered").isInstanceOf(IllegalArgumentException.class);
    }

    private static DeliveryFailureDecision expecting(boolean expected) {
        return new DeliveryFailureDecision(UUID.randomUUID(), 1, REDELIVER_SEPARATE, CUSTOMER, "asked again", null,
                null, null, null, null, java.math.BigDecimal.ZERO, null, java.math.BigDecimal.ZERO, null, null,
                UUID.randomUUID(), Instant.now(), false, null, null, null, expected, null, null);
    }

    private static ErrorCode code(Runnable action) {
        try {
            action.run();
        } catch (BusinessException e) {
            return e.errorCode();
        }
        throw new AssertionError("not refused");
    }
}
