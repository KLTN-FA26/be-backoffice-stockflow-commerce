package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * P8 (kltn-docs 15 §4.5 steps 15a-16b, §5.6; TT-1, TT-11, TT-19): a payable is chosen once as a credit; a credit is
 * used by offset receipts, given back by their voids, turned back into a refund when the customer changes their mind,
 * and its status always says its figures - every transition of §5.6.
 */
class CustomerCreditTest {

    private static final Instant AT = Instant.parse("2026-12-10T03:00:00Z");
    private static final UUID SALES = UUID.randomUUID();

    private static CustomerPayable payable(long amount) {
        Installment ofOrder = Installment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "HD-20261201-000001-1", "SO-20261201-000001", 1, "Đợt 1",
                InstallmentMilestone.AFTER_DELIVERY, null, null, BigDecimal.valueOf(1000), "VND", 10);
        return CustomerPayable.ofReduction(ofOrder, UUID.randomUUID(), BigDecimal.valueOf(amount), AT);
    }

    private static CustomerCredit credit(long amount) {
        CustomerPayable payable = payable(amount);
        return CustomerCredit.keep(payable, "KT-000001", BigDecimal.valueOf(amount), SALES, AT);
    }

    @Test
    @DisplayName("a payable: none -> REFUND -> CREDIT; CREDIT is final; a cancelled one takes no choice")
    void payableChoices() {
        CustomerPayable payable = payable(500);
        assertThat(payable.chooseRefund(SALES, CustomerPayable.ChoiceSource.SALES, null, AT)).isTrue();
        assertThat(payable.chooseRefund(SALES, CustomerPayable.ChoiceSource.SALES, null, AT)).as("again").isFalse();
        payable.chooseCredit(UUID.randomUUID(), SALES, CustomerPayable.ChoiceSource.CUSTOMER, "on the card", AT);
        assertThat(payable.choice()).isEqualTo(CustomerPayable.Choice.CREDIT);
        BusinessException again = catchThrowableOfType(BusinessException.class,
                () -> payable.chooseRefund(SALES, CustomerPayable.ChoiceSource.SALES, null, AT));
        assertThat(again.errorCode()).isEqualTo(ErrorCode.CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED);
        assertThat(again.details()).containsEntry("reason", "ALREADY_CREDIT");

        // A reduction's payable cancelled by a reversal before GT-43 (14/12/2026), as read back.
        CustomerPayable open = payable(500);
        CustomerPayable cancelled = new CustomerPayable(open.id(), open.orderId(), open.customerId(),
                open.orderNumber(), open.currency(), CustomerPayable.SourceKind.REDUCTION, null, open.reductionId(),
                null, open.amount(), null, null, null, null, null, null, AT, AT, 1L);
        assertThat(catchThrowableOfType(BusinessException.class, () -> cancelled.chooseCredit(UUID.randomUUID(), SALES,
                CustomerPayable.ChoiceSource.SALES, null, AT)).details()).containsEntry("reason", "CANCELLED");
    }

    @Test
    @DisplayName("OPEN -> OPEN (used in part) -> USED (used up) -> OPEN (an offset voided)")
    void usedAndRestored() {
        CustomerCredit credit = credit(500);
        credit.use(BigDecimal.valueOf(200));
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.OPEN);
        assertThat(credit.remaining()).isEqualByComparingTo("300");
        credit.use(BigDecimal.valueOf(300));
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.USED);
        credit.restore(BigDecimal.valueOf(200));
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.OPEN);
        assertThat(credit.remaining()).isEqualByComparingTo("200");
    }

    @Test
    @DisplayName("never more than is left, only while OPEN")
    void exceeds() {
        CustomerCredit credit = credit(500);
        BusinessException above = catchThrowableOfType(BusinessException.class,
                () -> credit.use(BigDecimal.valueOf(501)));
        assertThat(above.errorCode()).isEqualTo(ErrorCode.OFFSET_RECEIPT_EXCEEDS_CREDIT);
        credit.use(BigDecimal.valueOf(500));
        assertThat(catchThrowableOfType(BusinessException.class, () -> credit.use(BigDecimal.ONE)).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_CREDIT_NOT_OPEN);
    }

    @Test
    @DisplayName("the customer changes their mind: what is left becomes a refund, REFUNDED; a void restores it OPEN")
    void changeOfMind() {
        CustomerCredit credit = credit(500);
        credit.use(BigDecimal.valueOf(200));
        assertThat(credit.turnIntoRefund(SALES, "wants the money", AT)).isEqualByComparingTo("300");
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.REFUNDED);
        assertThat(credit.credited()).as("what the source order still has kept as credit").isEqualByComparingTo("200");
        assertThat(catchThrowableOfType(BusinessException.class, () -> credit.turnIntoRefund(SALES, "again", AT))
                .errorCode()).isEqualTo(ErrorCode.CUSTOMER_CREDIT_NOT_OPEN);
        credit.restore(BigDecimal.valueOf(200));
        assertThat(credit.status()).as("15 §5.6: REFUNDED -> OPEN by a void").isEqualTo(CustomerCredit.Status.OPEN);
        assertThat(credit.remaining()).isEqualByComparingTo("200");
    }

    @Test
    @DisplayName("a change of mind says why")
    void reasonRequired() {
        assertThat(catchThrowableOfType(BusinessException.class, () -> credit(500).turnIntoRefund(SALES, " ", AT))
                .errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a credit is kept of at most its payable (TT-19: what is still to refund)")
    void atMostThePayable() {
        CustomerPayable payable = payable(500);
        assertThat(CustomerCredit.keep(payable, "KT-000002", BigDecimal.valueOf(300), SALES, AT).amount())
                .isEqualByComparingTo("300");
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> CustomerCredit.keep(payable, "KT-000003", BigDecimal.valueOf(501), SALES, AT));
    }

    @Test
    @DisplayName("15 §5.2: phải hoàn - đã hoàn - đã chuyển thành khoản trừ = còn phải hoàn; kept counts as settled")
    void refundStanding() {
        UUID order = UUID.randomUUID();
        RefundStanding standing = RefundStanding.of(order, BigDecimal.valueOf(1000), BigDecimal.valueOf(300),
                BigDecimal.valueOf(500));
        assertThat(standing.remaining()).isEqualByComparingTo("200");
        assertThat(standing.status()).isEqualTo(RefundStanding.Status.PARTIALLY_REFUNDED);
        assertThat(RefundStanding.of(order, BigDecimal.valueOf(1000), BigDecimal.ZERO, BigDecimal.valueOf(1000))
                .status()).as("all kept as credit").isEqualTo(RefundStanding.Status.REFUNDED);
        assertThat(RefundStanding.of(order, BigDecimal.valueOf(1000), BigDecimal.ZERO, BigDecimal.ZERO).status())
                .isEqualTo(RefundStanding.Status.PENDING);
        assertThat(new CustomerMoneyBook.RefundFigures(BigDecimal.valueOf(1000), BigDecimal.valueOf(300),
                BigDecimal.valueOf(800)).remaining()).as("never below zero").isEqualByComparingTo("0");
        assertThat(com.stockflow.payment.api.RefundProgress.of(BigDecimal.valueOf(1000), BigDecimal.valueOf(300),
                BigDecimal.valueOf(500)).outstanding()).isEqualByComparingTo("200");
    }
}
