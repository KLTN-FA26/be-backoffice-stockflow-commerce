package com.stockflow.reporting.internal.domain;

import com.stockflow.payment.api.AccountingReadModel.DebtEvent;
import com.stockflow.payment.api.AccountingReadModel.DebtKind;
import com.stockflow.support.DemoData;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AccountingLedgerTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);
    private static final UUID ITEM = DemoData.demoId("ledger-unit:item");

    @Test
    void openingPlusMovementsEqualsClosingAndVoidsRestoreDebt() {
        var evidence = List.of(event(DAY.minusDays(3), DebtKind.CHARGE, 100),
                event(DAY.minusDays(2), DebtKind.RECEIPT, 30), event(DAY, DebtKind.RECEIPT_VOIDED, 30),
                event(DAY, DebtKind.REDUCTION, 20), event(DAY, DebtKind.REFUND, 15));
        var result = AccountingLedger.project(evidence, DAY, DAY);
        var balance = result.balances().getFirst();
        assertThat(balance.opening()).isEqualByComparingTo("70");
        assertThat(balance.debits()).isEqualByComparingTo("30");
        assertThat(balance.credits()).isEqualByComparingTo("20");
        assertThat(balance.closing()).isEqualByComparingTo("80");
        assertThat(balance.opening().add(balance.debits()).subtract(balance.credits()))
                .isEqualByComparingTo(balance.closing());
        assertThat(result.rows().getLast().debit()).isZero();
        assertThat(result.rows().getLast().runningBalance()).isEqualByComparingTo("80");
    }

    @Test
    void earlyPaymentsOnlyReduceOwedWhenReachedAndCancellationRemovesRemainingOwed() {
        var evidence = List.of(event(DAY.minusDays(1), DebtKind.RECEIPT, 40),
                event(DAY, DebtKind.CHARGE, 100), event(DAY.plusDays(1), DebtKind.CANCELLED, 100));
        assertThat(AccountingLedger.project(evidence, DAY.minusDays(1), DAY.minusDays(1))
                .balances().getFirst().closing()).isZero();
        var reached = AccountingLedger.project(evidence, DAY, DAY);
        assertThat(reached.balances().getFirst().closing()).isEqualByComparingTo("60");
        assertThat(reached.rows().getFirst().debit()).isEqualByComparingTo("60");
        assertThat(AccountingLedger.project(evidence, DAY, DAY.plusDays(1)).balances().getFirst().closing()).isZero();
        assertThat(AccountingLedger.reached(evidence, "VND", DAY, DAY)).isEqualByComparingTo("100");
    }

    @Test
    void beforeDeliveryAndRefundsAreVisibleWithoutChangingK3AndMissingDatesAreDisclosed() {
        var beforeDelivery = new DebtEvent(DAY, "before", ITEM, "VND", DebtKind.CHARGE,
                "HD", "HD", "SO", 1, "Before delivery", new BigDecimal("100"), false, "Outside K3");
        var undated = event(null, DebtKind.CHARGE, 300);
        var result = AccountingLedger.project(List.of(beforeDelivery, undated), DAY, DAY);
        assertThat(result.rows()).hasSize(1);
        assertThat(result.balances().getFirst().closing()).isZero();
        assertThat(result.undatedEvidence()).containsExactly(undated);
        assertThat(AccountingLedger.reached(List.of(beforeDelivery, undated), "VND", DAY, DAY)).isZero();
    }

    private static DebtEvent event(LocalDate day, DebtKind kind, long amount) {
        return new DebtEvent(day, kind.name(), ITEM, "VND", kind, "FT", "HD", "SO", 1,
                "Installment", BigDecimal.valueOf(amount), true, null);
    }
}
