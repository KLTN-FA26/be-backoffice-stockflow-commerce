package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.RedeliveryFees;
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
 * number - and refuses what the caller worked out wrong.
 */
class RedeliveryFeeServiceTest {

    private static final Instant AT = Instant.parse("2026-12-03T02:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID CONTRACT = UUID.randomUUID();

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final RedeliveryFeeService service = new RedeliveryFeeService(book);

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
}
