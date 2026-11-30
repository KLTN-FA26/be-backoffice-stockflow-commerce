package com.stockflow.payment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOP-DONG-API-2 §C3.1, §I (b): the address change surcharge's fee item in each settlement. A whole cancellation (always
 * before the first label, so before any trip to the new address) settles it as a row of the plan - unpaid it is
 * cancelled, what it was paid is collected and pays the agreed fee first; every other settlement leaves it as every fee
 * item is left: owed, never lowered, never cancelled, its money never refunded.
 *
 * <p>The contract: 2,200,000 with VAT, 1,100,000 on signing and 1,100,000 before delivery of batch 2; the surcharge
 * 1,000,000 + 10% VAT = 1,100,000, fee item 21.</p>
 */
class AddressChangeFeeSettlementTest {

    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID STAFF = UUID.randomUUID();

    private final UUID contractId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID batch2 = UUID.randomUUID();

    private Installment onSigning;
    private Installment beforeBatch2;

    private List<Installment> plan(long paidOnSigning) {
        onSigning = Installment.open(contractId, UUID.randomUUID(), orderId, UUID.randomUUID(), "HD-1", "SO-1", 1,
                "On signing", InstallmentMilestone.ON_SIGNING, null, null, dong(1_100_000), "VND", 3);
        onSigning.reach(AT.minusSeconds(864_000), DAY.minusDays(10));
        if (paidOnSigning > 0) {
            onSigning.pay(dong(paidOnSigning), AT.minusSeconds(86_400));
        }
        beforeBatch2 = Installment.open(contractId, UUID.randomUUID(), orderId, onSigning.customerId(), "HD-1",
                "SO-1", 2, "Batch 2", InstallmentMilestone.BEFORE_DELIVERY, batch2, 2, dong(1_100_000), "VND", null);
        return new ArrayList<>(List.of(onSigning, beforeBatch2));
    }

    private Installment surcharge(List<Installment> ofOrder, long paid) {
        Installment fee = Installment.openAddressChangeFee(onSigning, Installment.nextFeeSeq(ofOrder),
                "Address change fee", dong(1_100_000), AT.minusSeconds(3_600), DAY);
        if (paid > 0) {
            fee.pay(dong(paid), AT.minusSeconds(1_800));
        }
        ofOrder.add(fee);
        return fee;
    }

    private static BigDecimal dong(long amount) {
        return BigDecimal.valueOf(amount);
    }

    @Test
    @DisplayName("cancel: an unpaid surcharge is CANCELLED and collects nothing")
    void cancellationCancelsAnUnpaidSurcharge() {
        List<Installment> ofOrder = plan(600_000);
        Installment fee = surcharge(ofOrder, 0);

        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, OrderSettlement.Fee.none(), STAFF, AT, DAY);

        assertThat(fee.status()).isEqualTo(InstallmentStatus.CANCELLED);
        assertThat(fee.outstanding()).isZero();
        assertThat(outcome.changed()).contains(fee);
        assertThat(outcome.settlement().collected()).isEqualByComparingTo("600000");
        assertThat(outcome.settlement().refundable()).isEqualByComparingTo("600000");
        assertThat(outcome.feeItem()).isNull();
    }

    @Test
    @DisplayName("cancel: a surcharge paid in part is CANCELLED, what it was paid collected and refundable")
    void cancellationCollectsWhatTheSurchargeWasPaid() {
        List<Installment> ofOrder = plan(600_000);
        Installment fee = surcharge(ofOrder, 400_000);

        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, OrderSettlement.Fee.none(), STAFF, AT, DAY);

        assertThat(fee.status()).isEqualTo(InstallmentStatus.CANCELLED);
        assertThat(fee.paidAmount()).as("what it was paid stays on it").isEqualByComparingTo("400000");
        assertThat(outcome.settlement().collected()).isEqualByComparingTo("1000000");
        assertThat(outcome.settlement().surplus()).isEqualByComparingTo("1000000");
        assertThat(outcome.settlement().refundable()).isEqualByComparingTo("1000000");
    }

    @Test
    @DisplayName("cancel: a PAID surcharge stays PAID; its money pays the agreed fee first, the rest is refundable")
    void aPaidSurchargePaysTheFeeFirst() {
        List<Installment> ofOrder = plan(0);
        Installment fee = surcharge(ofOrder, 1_100_000);
        OrderSettlement.Fee agreed = new OrderSettlement.Fee(null, dong(500_000), "Printed cups",
                "500 cups printed before the cancellation", com.stockflow.payment.api.FeeBearer.CUSTOMER);

        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, agreed, STAFF, AT, DAY);

        assertThat(fee.status()).isEqualTo(InstallmentStatus.PAID);
        assertThat(outcome.changed()).doesNotContain(fee);
        assertThat(outcome.settlement().collected()).isEqualByComparingTo("1100000");
        assertThat(outcome.settlement().feeCovered()).isEqualByComparingTo("500000");
        assertThat(outcome.settlement().refundable()).isEqualByComparingTo("600000");
        assertThat(outcome.settlement().feeOwed()).isZero();
        assertThat(outcome.feeItem()).isNull();
    }

    @Test
    @DisplayName("cancel: a PAID surcharge with an agreed fee the company bears - nothing charged, all of it refundable")
    void aPaidSurchargeIsRefundedWholeWhenTheCompanyBearsTheFee() {
        List<Installment> ofOrder = plan(0);
        Installment fee = surcharge(ofOrder, 1_100_000);
        OrderSettlement.Fee agreed = new OrderSettlement.Fee(null, dong(500_000), "Printed cups",
                "500 cups printed before the cancellation", com.stockflow.payment.api.FeeBearer.COMPANY);

        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, agreed, STAFF, AT, DAY);

        assertThat(fee.status()).isEqualTo(InstallmentStatus.PAID);
        assertThat(outcome.settlement().collected()).isEqualByComparingTo("1100000");
        assertThat(outcome.settlement().fee()).as("charged to the customer").isZero();
        assertThat(outcome.settlement().feeCovered()).isZero();
        assertThat(outcome.settlement().refundable()).as("the whole surcharge paid").isEqualByComparingTo("1100000");
        assertThat(outcome.settlement().feeOwed()).isZero();
        assertThat(outcome.settlement().companyFee()).isEqualByComparingTo("500000");
        assertThat(outcome.feeItem()).isNull();
    }

    @Test
    @DisplayName("cancel: a cancellation fee item is still never cancelled, and its money is never collected")
    void aCancellationFeeItemIsStillNeverCancelled() {
        List<Installment> ofOrder = plan(0);
        Installment cancellationFee = Installment.openFee(onSigning, Installment.nextFeeSeq(ofOrder),
                "Fee for the rest closed", dong(200_000), AT.minusSeconds(7_200), DAY);
        cancellationFee.pay(dong(50_000), AT.minusSeconds(3_600));
        ofOrder.add(cancellationFee);
        Installment surcharge = surcharge(ofOrder, 0);

        OrderSettlement.Outcome outcome = OrderSettlement.cancel(ofOrder, OrderSettlement.Fee.none(), STAFF, AT, DAY);

        assertThat(surcharge.seq()).as("numbered after the fee item before it").isEqualTo(22);
        assertThat(cancellationFee.status()).isEqualTo(InstallmentStatus.PARTIALLY_PAID);
        assertThat(cancellationFee.cancel(AT)).isFalse();
        assertThat(outcome.settlement().collected()).isZero();
        assertThat(surcharge.status()).isEqualTo(InstallmentStatus.CANCELLED);
    }

    @Test
    @DisplayName("closure of the rest: a DUE surcharge is left as it was - not lowered, not cancelled, not refunded")
    void aClosureLeavesTheSurchargeOwed() {
        List<Installment> ofOrder = plan(1_100_000);
        Installment fee = surcharge(ofOrder, 300_000);

        OrderSettlement.Outcome outcome = OrderSettlement.closeRemainder(ofOrder, UUID.randomUUID(),
                dong(1_100_000), OrderSettlement.Fee.none(), STAFF, AT, DAY, Set.of(), BigDecimal.ZERO, Set.of());

        assertThat(fee.status()).isEqualTo(InstallmentStatus.PARTIALLY_PAID);
        assertThat(fee.reducedAmount()).isZero();
        assertThat(fee.outstanding()).isEqualByComparingTo("800000");
        assertThat(outcome.changed()).doesNotContain(fee);
        assertThat(outcome.settlement().reductions()).noneMatch(r -> r.installmentId().equals(fee.id()));
        assertThat(outcome.settlement().collected()).as("its money is its own").isEqualByComparingTo("1100000");
    }

    @Test
    @DisplayName("shipment returned: a DUE surcharge is left as it was - not lowered, not cancelled, not refunded")
    void aShipmentReturnLeavesTheSurchargeOwed() {
        List<Installment> ofOrder = plan(1_100_000);
        Installment fee = surcharge(ofOrder, 0);

        OrderSettlement.Outcome outcome = OrderSettlement.shipmentReturned(ofOrder, UUID.randomUUID(),
                UUID.randomUUID(), null, dong(1_100_000), BigDecimal.ZERO, Set.of(), BigDecimal.ZERO, STAFF, AT, DAY);

        assertThat(fee.status()).isEqualTo(InstallmentStatus.DUE);
        assertThat(fee.outstanding()).isEqualByComparingTo("1100000");
        assertThat(outcome.changed()).doesNotContain(fee);
        assertThat(outcome.settlement().collected()).isEqualByComparingTo("1100000");
        assertThat(outcome.settlement().refundable()).as("only what the plan collected comes back")
                .isLessThanOrEqualTo(dong(1_100_000));
    }
}
