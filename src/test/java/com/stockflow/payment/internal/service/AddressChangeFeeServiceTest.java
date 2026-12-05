package com.stockflow.payment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.payment.api.AddressChangeFees;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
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
 * HOP-DONG-API-2 §C3.1, §B1.4: {@link AddressChangeFeeService#charge} opens the surcharge's fee item - surcharge plus its
 * VAT, due in three days from the change, the contract's next fee number - and refuses what the caller worked out wrong.
 */
class AddressChangeFeeServiceTest {

    private static final Instant AT = Instant.parse("2026-12-01T18:30:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID CONTRACT = UUID.randomUUID();

    private final InstallmentBook book = mock(InstallmentBook.class);
    private final AddressChangeFeeService service = new AddressChangeFeeService(book);

    private List<Installment> plan() {
        Installment onSigning = Installment.open(CONTRACT, UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-1",
                "SO-1", 1, "On signing", InstallmentMilestone.ON_SIGNING, null, null, new BigDecimal("2200000"),
                "VND", 3);
        return new ArrayList<>(List.of(onSigning));
    }

    private static AddressChangeFees.ChargeAddressChange command(String surcharge, String tax) {
        return new AddressChangeFees.ChargeAddressChange(ORDER, UUID.randomUUID(),
                surcharge == null ? null : new BigDecimal(surcharge), tax == null ? null : new BigDecimal(tax),
                UUID.randomUUID(), AT);
    }

    private Installment saved() {
        ArgumentCaptor<Installment> captor = ArgumentCaptor.forClass(Installment.class);
        verify(book).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("the item owes surcharge + VAT, is due in three days on the business day of the change, fee number 21")
    void opensTheItemDueAtOnce() {
        when(book.lockOfOrder(ORDER)).thenReturn(plan());
        when(book.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        UUID id = service.charge(command("1000005", "100001"));

        Installment fee = saved();
        assertThat(fee.id()).isEqualTo(id);
        assertThat(fee.milestone()).isEqualTo(InstallmentMilestone.ADDRESS_CHANGE_FEE);
        assertThat(fee.isFeeItem()).isTrue();
        assertThat(fee.contractInstallmentId()).isNull();
        assertThat(fee.deliveryBatchId()).isNull();
        assertThat(fee.amount()).isEqualByComparingTo("1100006");
        assertThat(fee.seq()).isEqualTo(Installment.FIRST_FEE_SEQ);
        assertThat(fee.name()).as("O2: named in the business's language, from the Vietnamese bundle")
                .isEqualTo(java.util.ResourceBundle.getBundle("i18n.messages", java.util.Locale.forLanguageTag("vi"))
                        .getString("payment.fee-item-name.ADDRESS_CHANGE_FEE"))
                .isNotEqualTo("Address change fee");
        assertThat(fee.status()).isEqualTo(InstallmentStatus.DUE);
        assertThat(fee.dueDays()).isEqualTo(3);
        assertThat(fee.reachedAt()).isEqualTo(AT);
        assertThat(fee.dueDate()).as("the business day (Asia/Ho_Chi_Minh) of 18:30 UTC")
                .isEqualTo(LocalDate.of(2026, 12, 5));
        assertThat(fee.contractId()).isEqualTo(CONTRACT);
    }

    @Test
    @DisplayName("a surcharge with no VAT (rate 0) is the surcharge alone")
    void aZeroVatIsAccepted() {
        when(book.lockOfOrder(ORDER)).thenReturn(plan());
        service.charge(command("500000", "0"));
        assertThat(saved().amount()).isEqualByComparingTo("500000");
    }

    @Test
    @DisplayName("numbered after the contract's other fee items - a cancellation fee item's number is taken")
    void takesTheNextFreeFeeNumber() {
        List<Installment> ofOrder = plan();
        ofOrder.add(Installment.openFee(ofOrder.getFirst(), 21, "Fee for the rest closed", BigDecimal.TEN, AT,
                LocalDate.of(2026, 12, 1)));
        when(book.lockOfOrder(ORDER)).thenReturn(ofOrder);
        service.charge(command("100", "10"));
        assertThat(saved().seq()).isEqualTo(22);
    }

    @Test
    @DisplayName("a zero, negative or fractional surcharge, and a negative or fractional VAT, are refused")
    void refusesWhatTheCallerWorkedOutWrong() {
        for (String[] wrong : new String[][] {{"0", "0"}, {"-1", "0"}, {"100.5", "10"}, {"100", "-1"},
                {"100", "10.4"}, {null, "0"}, {"100", null}}) {
            assertThatThrownBy(() -> service.charge(command(wrong[0], wrong[1])))
                    .as("%s + %s", wrong[0], wrong[1]).isInstanceOf(IllegalArgumentException.class);
        }
        verify(book, never()).save(any());
        verify(book, never()).lockOfOrder(any());
    }

    @Test
    @DisplayName("an order with no signed contract's installments has nothing to charge it on")
    void refusesAnOrderWithoutInstallments() {
        when(book.lockOfOrder(ORDER)).thenReturn(List.of());
        assertThatThrownBy(() -> service.charge(command("100", "10"))).isInstanceOf(IllegalStateException.class);
        verify(book, never()).save(any());
    }

    @Test
    @DisplayName("a contract whose fee numbers are all taken refuses as a cancellation's fee item does")
    void refusesPastTheLastFeeNumber() {
        List<Installment> ofOrder = plan();
        for (int seq = Installment.FIRST_FEE_SEQ; seq <= Installment.LAST_FEE_SEQ; seq++) {
            ofOrder.add(Installment.openFee(ofOrder.getFirst(), seq, "Fee", BigDecimal.ONE, AT,
                    LocalDate.of(2026, 12, 1)));
        }
        when(book.lockOfOrder(ORDER)).thenReturn(ofOrder);
        assertThatThrownBy(() -> service.charge(command("100", "10")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("no room for another fee item")
                .extracting(e -> ((BusinessException) e).errorCode())
                .as("round 6 m6-2: a 409, never a 500")
                .isEqualTo(ErrorCode.CONTRACT_FEE_ITEMS_EXHAUSTED);
    }
}
