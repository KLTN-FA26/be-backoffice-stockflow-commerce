package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * HOP-DONG-API-2 §C7 (D46, D50): a fee the company bears settles the customer exactly as with no fee - no fee item,
 * everything collected above the goods refundable - and is kept on the settlement as the company's cost, with its reason
 * and detail.
 *
 * <p>The contract: 2,000,000, 1,000,000 on signing (paid) and 1,000,000 before delivery of batch 2.</p>
 */
class OrderSettlementFeeBearerTest {

    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private final UUID contractId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();

    private List<Installment> plan() {
        Installment onSigning = Installment.open(contractId, UUID.randomUUID(), orderId, UUID.randomUUID(), "HD-1",
                "SO-1", 1, "On signing", InstallmentMilestone.ON_SIGNING, null, null, dong(1_000_000), "VND", 0);
        onSigning.reach(AT.minusSeconds(86_400), DAY.minusDays(1));
        onSigning.pay(dong(1_000_000), AT.minusSeconds(3_600));
        Installment before = Installment.open(contractId, UUID.randomUUID(), orderId, onSigning.customerId(), "HD-1",
                "SO-1", 2, "Batch 2", InstallmentMilestone.BEFORE_DELIVERY, UUID.randomUUID(), 2, dong(1_000_000),
                "VND", null);
        return List.of(onSigning, before);
    }

    private static BigDecimal dong(long amount) {
        return BigDecimal.valueOf(amount);
    }

    @Test
    @DisplayName("cancel, the company bearing 1,500,000: no fee item, all 1,000,000 collected refundable")
    void aCancellationTheCompanyBearsSettlesAsWithNoFee() {
        OrderSettlement.Outcome outcome = OrderSettlement.cancel(plan(),
                OrderSettlement.Fee.borneByCompany(dong(1_500_000), "Printed", "Agreed"), UUID.randomUUID(), AT, DAY);
        OrderSettlement s = outcome.settlement();
        assertThat(s.fee()).isZero();
        assertThat(s.feeCovered()).isZero();
        assertThat(s.refundable()).isEqualByComparingTo("1000000");
        assertThat(s.feeOwed()).isZero();
        assertThat(outcome.feeItem()).isNull();
        assertThat(s.feeBearer()).isEqualTo(OrderSettlement.FeeBearer.COMPANY);
        assertThat(s.companyFeeAmount()).isEqualByComparingTo("1500000");
        assertThat(s.feeTerms().reason()).isEqualTo("Printed");
    }

    @Test
    @DisplayName("cancel, the customer bearing the same amount: it is paid from what was collected, the rest owed")
    void theCustomersFeeIsStillPaidFirst() {
        OrderSettlement.Outcome outcome = OrderSettlement.cancel(plan(),
                new OrderSettlement.Fee(null, dong(1_500_000), "Printed", "Agreed"), UUID.randomUUID(), AT, DAY);
        assertThat(outcome.settlement().feeBearer()).isEqualTo(OrderSettlement.FeeBearer.CUSTOMER);
        assertThat(outcome.settlement().companyFeeAmount()).isZero();
        assertThat(outcome.settlement().refundable()).isZero();
        assertThat(outcome.feeItem().amount()).isEqualByComparingTo("500000");
    }

    @Test
    @DisplayName("close the rest, the company bearing the fee: nothing of the customer's kept, bounded by the goods")
    void aClosureTheCompanyBears() {
        OrderSettlement.Outcome outcome = OrderSettlement.closeRemainder(plan(), UUID.randomUUID(), dong(1_000_000),
                OrderSettlement.Fee.borneByCompany(dong(400_000), "Printed", "Agreed"), UUID.randomUUID(), AT, DAY,
                Set.of(), BigDecimal.ZERO, Set.of());
        assertThat(outcome.feeItem()).isNull();
        assertThat(outcome.settlement().fee()).isZero();
        assertThat(outcome.settlement().companyFeeAmount()).isEqualByComparingTo("400000");
        assertThat(outcome.settlement().refundable()).isEqualByComparingTo(outcome.settlement().surplus());

        assertThatThrownBy(() -> OrderSettlement.closeRemainder(plan(), UUID.randomUUID(), dong(1_000_000),
                OrderSettlement.Fee.borneByCompany(dong(1_000_001), "Printed", "Agreed"), UUID.randomUUID(), AT, DAY,
                Set.of(), BigDecimal.ZERO, Set.of()))
                .as("17 §4.8 step 33 whoever bears it").isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("the company bears an agreed whole amount with its reason - never a share, never nothing")
    void theCompanysFeeIsAnAgreedAmount() {
        assertThatThrownBy(() -> new OrderSettlement.Fee(BigDecimal.TEN, null, null, null,
                OrderSettlement.FeeBearer.COMPANY, dong(100))).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> OrderSettlement.Fee.borneByCompany(BigDecimal.ZERO, "r", "d"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> OrderSettlement.Fee.borneByCompany(new BigDecimal("10.5"), "r", "d"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> OrderSettlement.Fee.borneByCompany(dong(100), null, null))
                .isInstanceOf(BusinessException.class);
        assertThat(OrderSettlement.Fee.none().bearer()).isNull();
        assertThat(new OrderSettlement.Fee(BigDecimal.TEN, null, null, null).bearer())
                .isEqualTo(OrderSettlement.FeeBearer.CUSTOMER);
    }
}
