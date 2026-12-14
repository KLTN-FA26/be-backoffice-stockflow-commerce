package com.stockflow.payment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.PaymentReceiptRecorded;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.payment.api.HandedOverGoods;
import com.stockflow.payment.api.InstallmentOrder;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.CustomerCredit;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.domain.SettlementBook;
import com.stockflow.payment.internal.repository.InstallmentSearch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P8 (kltn-docs 15 §4.2 step 6c, §4.4 step 13a, BR-36; TT-15, TT-22): an offset receipt pays one installment - or, since
 * TT-22 (14/12/2026), one fee item - of another order of the credit's customer out of an OPEN credit, at most what is
 * left of it and what the item owes; never the credit's own order, never another customer's. Voided, it gives the
 * credit back.
 */
class OffsetReceiptTest {

    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID ACCOUNTANT = UUID.randomUUID();

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final SettlementBook settlements = mock(SettlementBook.class);
    private final InstallmentOrders orders = mock(InstallmentOrders.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final CustomerMoneyBook money = mock(CustomerMoneyBook.class);
    private final PaymentReceiptService service = new PaymentReceiptService(book, settlements,
            mock(InstallmentSearch.class), orders, customers, events, Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID sourceOrder = UUID.randomUUID();
    private final UUID otherOrder = UUID.randomUUID();
    private Installment target;
    private CustomerCredit credit;

    private static Installment installment(UUID order, UUID customer, InstallmentMilestone milestone, long amount) {
        Installment i = Installment.open(UUID.randomUUID(), UUID.randomUUID(), order, customer, "HD-20261201-000002-1",
                "SO-20261201-000002", 2, "Đợt 2", milestone, null, null, BigDecimal.valueOf(amount), "VND", 10);
        i.reach(NOW, LocalDate.of(2026, 12, 1));
        return i;
    }

    @BeforeEach
    void setUp() {
        service.money(money);
        when(customers.findById(any())).thenReturn(Optional.of(mock(CustomerSummary.class)));
        target = installment(otherOrder, CUSTOMER, InstallmentMilestone.AFTER_DELIVERY, 1_000_000);
        Installment ofSource = installment(sourceOrder, CUSTOMER, InstallmentMilestone.AFTER_DELIVERY, 1_000_000);
        CustomerPayable payable = CustomerPayable.ofReduction(ofSource, UUID.randomUUID(), BigDecimal.valueOf(300_000),
                NOW);
        credit = CustomerCredit.keep(payable, "KT-000001", BigDecimal.valueOf(300_000), ACCOUNTANT, NOW);
        when(money.findCredit(credit.id())).thenReturn(Optional.of(credit));
        when(money.lockCredit(credit.id())).thenReturn(Optional.of(credit));
        when(book.find(target.id())).thenReturn(Optional.of(target));
        when(book.lock(anyCollection())).thenAnswer(call -> List.of(target));
        when(book.record(any())).thenAnswer(call -> call.getArgument(0));
        when(orders.lockForPayment(any())).thenAnswer(call -> Optional.of(new InstallmentOrder(call.getArgument(0),
                "SO-x", CUSTOMER, "DELIVERED", "VND", false, false)));
        when(orders.handedOverGoods(any())).thenReturn(HandedOverGoods.NONE);
    }

    private PaymentReceiptService.RecordOffsetCommand offset(UUID customer, long amount) {
        return new PaymentReceiptService.RecordOffsetCommand(customer, credit.id(), null,
                new PaymentReceipt.Payment(target.id(), BigDecimal.valueOf(amount)), ACCOUNTANT);
    }

    @Test
    @DisplayName("pays the installment of another order out of the credit: received today, no reference, credit used")
    void pays() {
        var detail = service.recordOffset(offset(CUSTOMER, 200_000));

        PaymentReceipt receipt = detail.receipt();
        assertThat(receipt.kind()).isEqualTo(PaymentReceipt.Kind.OFFSET);
        assertThat(receipt.reference()).isNull();
        assertThat(receipt.customerCreditId()).isEqualTo(credit.id());
        assertThat(receipt.receivedOn()).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(target.status()).isEqualTo(InstallmentStatus.PARTIALLY_PAID);
        assertThat(credit.usedAmount()).isEqualByComparingTo("200000");
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.OPEN);
        verify(money).update(credit);
        verify(events).publishEvent(any(PaymentReceiptRecorded.class));
    }

    @Test
    @DisplayName("never against the credit's own order (BR-36)")
    void notItself() {
        target = installment(sourceOrder, CUSTOMER, InstallmentMilestone.AFTER_DELIVERY, 1_000_000);
        when(book.find(target.id())).thenReturn(Optional.of(target));
        assertThat(catchThrowableOfType(BusinessException.class, () -> service.recordOffset(offset(CUSTOMER, 1)))
                .errorCode()).isEqualTo(ErrorCode.OFFSET_RECEIPT_SELF);
        verify(book, never()).record(any());
    }

    @Test
    @DisplayName("never another customer's credit or installment")
    void sameCustomer() {
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> service.recordOffset(offset(UUID.randomUUID(), 1))).errorCode())
                .isEqualTo(ErrorCode.INSTALLMENT_CUSTOMER_MISMATCH);
    }

    @Test
    @DisplayName("at most what is left of the credit")
    void exceeds() {
        BusinessException refused = catchThrowableOfType(BusinessException.class,
                () -> service.recordOffset(offset(CUSTOMER, 300_001)));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.OFFSET_RECEIPT_EXCEEDS_CREDIT);
        assertThat(target.paidAmount()).isEqualByComparingTo("0");
    }

    private Installment feeOf(UUID order, InstallmentMilestone kind, long amount) {
        Installment plan = installment(order, CUSTOMER, InstallmentMilestone.AFTER_DELIVERY, 1_000_000);
        LocalDate day = LocalDate.of(2026, 12, 10);
        Installment fee = switch (kind) {
            case FAILED_TRIP_FEE -> Installment.openFailedTripFee(plan, 21, "Phí giao lại hàng",
                    BigDecimal.valueOf(amount), NOW, day);
            case CANCELLATION_FEE -> Installment.openFee(plan, 21, "Phí huỷ", BigDecimal.valueOf(amount), NOW, day);
            case ADDRESS_CHANGE_FEE -> Installment.openAddressChangeFee(plan, 21, "Phụ phí đổi địa chỉ",
                    BigDecimal.valueOf(amount), NOW, day);
            default -> throw new IllegalArgumentException(kind.name());
        };
        when(book.find(fee.id())).thenReturn(Optional.of(fee));
        return fee;
    }

    @Test
    @DisplayName("TT-22: pays a redelivery fee item of another order - in full, PAID; the credit used; outside the bank")
    void paysAFeeItem() {
        target = feeOf(otherOrder, InstallmentMilestone.FAILED_TRIP_FEE, 100_000);

        var detail = service.recordOffset(offset(CUSTOMER, 100_000));

        assertThat(detail.receipt().kind()).isEqualTo(PaymentReceipt.Kind.OFFSET);
        assertThat(detail.receipt().reference()).isNull();
        assertThat(target.status()).isEqualTo(InstallmentStatus.PAID);
        assertThat(credit.usedAmount()).isEqualByComparingTo("100000");
        assertThat(credit.remaining()).isEqualByComparingTo("200000");
        verify(events).publishEvent(org.mockito.ArgumentMatchers.<PaymentReceiptRecorded>argThat(e ->
                e.lines().getFirst().milestone().equals("FAILED_TRIP_FEE")));
    }

    @Test
    @DisplayName("TT-22: a cancellation fee and an address change surcharge too, in part")
    void paysOtherFeeItems() {
        target = feeOf(otherOrder, InstallmentMilestone.CANCELLATION_FEE, 500_000);
        service.recordOffset(offset(CUSTOMER, 150_000));
        assertThat(target.status()).isEqualTo(InstallmentStatus.PARTIALLY_PAID);
        target = feeOf(otherOrder, InstallmentMilestone.ADDRESS_CHANGE_FEE, 50_000);
        service.recordOffset(offset(CUSTOMER, 50_000));
        assertThat(target.status()).isEqualTo(InstallmentStatus.PAID);
        assertThat(credit.usedAmount()).isEqualByComparingTo("200000");
    }

    @Test
    @DisplayName("TT-22: at most what the fee item owes, and what is left of the credit")
    void feeCaps() {
        target = feeOf(otherOrder, InstallmentMilestone.FAILED_TRIP_FEE, 100_000);
        assertThat(catchThrowableOfType(BusinessException.class, () -> service.recordOffset(offset(CUSTOMER, 100_001)))
                .errorCode()).isEqualTo(ErrorCode.PAYMENT_RECEIPT_EXCEEDS_OUTSTANDING);
        target = feeOf(otherOrder, InstallmentMilestone.CANCELLATION_FEE, 1_000_000);
        assertThat(catchThrowableOfType(BusinessException.class, () -> service.recordOffset(offset(CUSTOMER, 300_001)))
                .errorCode()).isEqualTo(ErrorCode.OFFSET_RECEIPT_EXCEEDS_CREDIT);
        verify(book, never()).record(any());
    }

    @Test
    @DisplayName("TT-22: never a fee item of the credit's own order")
    void notItsOwnFee() {
        target = feeOf(sourceOrder, InstallmentMilestone.FAILED_TRIP_FEE, 100_000);
        assertThat(catchThrowableOfType(BusinessException.class, () -> service.recordOffset(offset(CUSTOMER, 1)))
                .errorCode()).isEqualTo(ErrorCode.OFFSET_RECEIPT_SELF);
    }

    @Test
    @DisplayName("TT-22: a cancelled order's fee item is what it still owes - paid; its other installments are not")
    void cancelledOrder() {
        when(orders.lockForPayment(any())).thenAnswer(call -> Optional.of(new InstallmentOrder(call.getArgument(0),
                "SO-x", CUSTOMER, "CANCELLED", "VND", false, false)));
        assertThat(catchThrowableOfType(BusinessException.class, () -> service.recordOffset(offset(CUSTOMER, 1)))
                .errorCode()).isEqualTo(ErrorCode.INSTALLMENT_NOT_PAYABLE);
        target = feeOf(otherOrder, InstallmentMilestone.CANCELLATION_FEE, 200_000);
        service.recordOffset(offset(CUSTOMER, 200_000));
        assertThat(target.status()).isEqualTo(InstallmentStatus.PAID);
    }

    @Test
    @DisplayName("TT-22: a fee item's offset voided - the fee owes it again, the credit gets it back (13a)")
    void feeVoidRestores() {
        target = feeOf(otherOrder, InstallmentMilestone.FAILED_TRIP_FEE, 100_000);
        PaymentReceipt receipt = service.recordOffset(offset(CUSTOMER, 100_000)).receipt();
        when(book.findReceipt(receipt.id())).thenReturn(Optional.of(receipt));
        when(book.lockReceipt(receipt.id())).thenReturn(Optional.of(receipt));
        when(book.ofOrder(otherOrder)).thenReturn(List.of(target));
        when(book.saveVoided(any())).thenAnswer(call -> call.getArgument(0));
        when(settlements.ofOrder(any())).thenReturn(List.of());

        service.voidReceipt(new PaymentReceiptService.VoidReceiptCommand(receipt.id(), "wrong item", false,
                ACCOUNTANT));

        assertThat(target.paidAmount()).isEqualByComparingTo("0");
        assertThat(credit.usedAmount()).isEqualByComparingTo("0");
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.OPEN);
    }

    @Test
    @DisplayName("voided: the installment owes it again and the credit gets it back, OPEN (13a)")
    void voidRestores() {
        PaymentReceipt receipt = service.recordOffset(offset(CUSTOMER, 300_000)).receipt();
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.USED);
        when(book.findReceipt(receipt.id())).thenReturn(Optional.of(receipt));
        when(book.lockReceipt(receipt.id())).thenReturn(Optional.of(receipt));
        when(book.ofOrder(otherOrder)).thenReturn(List.of(target));
        when(book.saveVoided(any())).thenAnswer(call -> call.getArgument(0));
        when(settlements.ofOrder(any())).thenReturn(List.of());

        service.voidReceipt(new PaymentReceiptService.VoidReceiptCommand(receipt.id(), "wrong order", false,
                ACCOUNTANT));

        assertThat(target.paidAmount()).isEqualByComparingTo("0");
        assertThat(credit.status()).isEqualTo(CustomerCredit.Status.OPEN);
        assertThat(credit.remaining()).isEqualByComparingTo("300000");
    }
}
