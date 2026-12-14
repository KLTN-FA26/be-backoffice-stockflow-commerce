package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.RedeliveryFees;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery spec PR 2 (15 §4.10 step 30): {@link RedeliveryFeeService#charge} opens the revived FAILED_TRIP_FEE
 * item at the redelivery handover - the fee plus the VAT fixed at the decision, due with three days to pay, the contract's next fee
 * number - and refuses what the caller worked out wrong. GT-44: {@link RedeliveryFeeService#cancelWithdrawn} cancels
 * the item of a decision Sales withdrew; what was paid on it is a FEE_CANCELLED payable of the order.
 */
class RedeliveryFeeServiceTest {

    private static final Instant AT = Instant.parse("2026-12-03T02:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID CONTRACT = UUID.randomUUID();

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final CustomerMoneyBook money = mock(CustomerMoneyBook.class);
    private final RedeliveryFeeService service = new RedeliveryFeeService(book);

    {
        service.money(money);
    }

    private List<Installment> plan() {
        Installment onSigning = Installment.open(CONTRACT, UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-1",
                "SO-1", 1, "On signing", InstallmentMilestone.ON_SIGNING, null, null, new BigDecimal("2200000"),
                "VND", 3);
        return new ArrayList<>(List.of(onSigning));
    }

    private static RedeliveryFees.ChargeRedelivery command(String net, String tax) {
        return new RedeliveryFees.ChargeRedelivery(ORDER, UUID.randomUUID(), net == null ? null : new BigDecimal(net),
                tax == null ? null : new BigDecimal(tax), UUID.randomUUID(), AT);
    }

    @Test
    @DisplayName("the item owes fee + VAT, FAILED_TRIP_FEE, with three days to pay, the next fee number")
    void opensTheItemWithThreeDaysToPay() {
        when(book.lockOfOrder(ORDER)).thenReturn(plan());
        when(book.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        UUID id = service.charge(command("500000", "40000"));

        ArgumentCaptor<Installment> captor = ArgumentCaptor.forClass(Installment.class);
        verify(book).save(captor.capture());
        Installment fee = captor.getValue();
        assertThat(fee.id()).isEqualTo(id);
        assertThat(fee.milestone()).isEqualTo(InstallmentMilestone.FAILED_TRIP_FEE);
        assertThat(fee.isFeeItem()).isTrue();
        assertThat(fee.amount()).isEqualByComparingTo("540000");
        assertThat(fee.seq()).isEqualTo(Installment.FIRST_FEE_SEQ);
        assertThat(fee.status()).isEqualTo(InstallmentStatus.DUE);
        assertThat(fee.reachedAt()).isEqualTo(AT);
        assertThat(fee.dueDays()).isEqualTo(3);
        assertThat(fee.dueDate()).isEqualTo(java.time.LocalDate.ofInstant(AT, InstallmentService.BUSINESS_ZONE)
                .plusDays(3));
        assertThat(fee.deliveryBatchId()).isNull();
        assertThat(fee.name()).isEqualTo(java.util.ResourceBundle.getBundle("i18n.messages",
                java.util.Locale.forLanguageTag("vi")).getString("payment.fee-item-name.FAILED_TRIP_FEE"));
    }

    @Test
    @DisplayName("a fee of 0 or a fraction, a negative VAT, or an order without a signed plan is a defect, not a charge")
    void refusesWhatTheCallerGotWrong() {
        when(book.lockOfOrder(ORDER)).thenReturn(plan());
        assertThatThrownBy(() -> service.charge(command("0", "0"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.charge(command("10.5", "1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.charge(command("100", "-1"))).isInstanceOf(IllegalArgumentException.class);
        when(book.lockOfOrder(ORDER)).thenReturn(new ArrayList<>());
        assertThatThrownBy(() -> service.charge(command("100", "8"))).isInstanceOf(IllegalStateException.class);
        verify(book, never()).save(any());
    }

    private Installment feeItem(List<Installment> plan) {
        return Installment.openFailedTripFee(plan.getFirst(), Installment.FIRST_FEE_SEQ, "Phí giao lại hàng",
                new BigDecimal("324000"), AT, java.time.LocalDate.ofInstant(AT, InstallmentService.BUSINESS_ZONE));
    }

    @Test
    @DisplayName("GT-44: a fee unpaid is cancelled and nothing is owed back")
    void withdrawnUnpaid() {
        List<Installment> plan = plan();
        Installment fee = feeItem(plan);
        plan.add(fee);
        when(book.lockOfOrder(ORDER)).thenReturn(plan);
        when(book.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        BigDecimal paid = service.cancelWithdrawn(ORDER, UUID.randomUUID(), fee.id(), AT.plusSeconds(60));

        assertThat(paid).isEqualByComparingTo("0");
        assertThat(fee.status()).isEqualTo(InstallmentStatus.CANCELLED);
        verify(money, never()).insert(any(CustomerPayable.class));
    }

    @Test
    @DisplayName("GT-44: a fee paid in part is cancelled all the same; what was paid is a FEE_CANCELLED payable")
    void withdrawnPaidInPart() {
        List<Installment> plan = plan();
        Installment fee = feeItem(plan);
        fee.pay(new BigDecimal("100000"), AT);
        plan.add(fee);
        when(book.lockOfOrder(ORDER)).thenReturn(plan);
        when(book.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        UUID caseId = UUID.randomUUID();

        BigDecimal paid = service.cancelWithdrawn(ORDER, caseId, fee.id(), AT.plusSeconds(60));

        assertThat(paid).isEqualByComparingTo("100000");
        assertThat(fee.status()).isEqualTo(InstallmentStatus.CANCELLED);
        ArgumentCaptor<CustomerPayable> payable = ArgumentCaptor.forClass(CustomerPayable.class);
        verify(money).insert(payable.capture());
        assertThat(payable.getValue().sourceKind()).isEqualTo(CustomerPayable.SourceKind.FEE_CANCELLED);
        assertThat(payable.getValue().amount()).isEqualByComparingTo("100000");
        assertThat(payable.getValue().feeInstallmentId()).isEqualTo(fee.id());
        assertThat(payable.getValue().sourceId()).isEqualTo(fee.id());
        assertThat(payable.getValue().failureCaseId()).isEqualTo(caseId);
        assertThat(payable.getValue().orderId()).isEqualTo(ORDER);
    }

    @Test
    @DisplayName("GT-44: a fee cancelled already is left as it is")
    void withdrawnTwice() {
        List<Installment> plan = plan();
        Installment fee = feeItem(plan);
        fee.cancelFailedTripFee(AT);
        plan.add(fee);
        when(book.lockOfOrder(ORDER)).thenReturn(plan);

        assertThat(service.cancelWithdrawn(ORDER, UUID.randomUUID(), fee.id(), AT.plusSeconds(60)))
                .isEqualByComparingTo("0");
        verify(book, never()).save(any());
        verify(money, never()).insert(any(CustomerPayable.class));
    }
}
