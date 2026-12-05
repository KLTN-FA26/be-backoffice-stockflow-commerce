package com.stockflow.reporting.internal.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AccountingReceivableTest {
    @Test
    void addsAllSigningUnpaidWithoutChangingExposureOrExistingOverdueBuckets() {
        var z = BigDecimal.ZERO;
        var row = new ReceivableLine(UUID.randomUUID(), "KH1", "Customer", "VND", new BigDecimal("100"), z,
                new BigDecimal("100"), z, z, z, new BigDecimal("50"), new BigDecimal("20"),
                new BigDecimal("1000"), 30, null, 1, new BigDecimal("40"));
        assertThat(row.totalOwed()).isEqualByComparingTo("140");
        assertThat(row.overdue()).isEqualByComparingTo("100");
        assertThat(row.overdueForCreditCheck()).isEqualByComparingTo("120");
        assertThat(row.creditUsed()).isEqualByComparingTo("150");
        assertThat(row.available()).isEqualByComparingTo("850");
        var total = ReceivableTotals.of(List.of(row, row)).getFirst();
        assertThat(total.signingUnpaid()).isEqualByComparingTo("80");
        assertThat(total.totalOwed()).isEqualByComparingTo("280");
        assertThat(total.overdueForCreditCheck()).isEqualByComparingTo("240");
    }

    @Test
    void aSigningOnlyCustomerIsCountedButNotOverdueUntilTheSigningInstallmentIsLate() {
        var z = BigDecimal.ZERO;
        var signingOnly = new ReceivableLine(UUID.randomUUID(), "KH2", "Signing only", "VND", z, z, z, z, z, z, z, z,
                new BigDecimal("1000"), 30, null, 0, new BigDecimal("300"));
        assertThat(signingOnly.totalOwed()).isEqualByComparingTo("300");
        assertThat(signingOnly.hasOverdue()).isFalse();
        var total = ReceivableTotals.of(List.of(signingOnly)).getFirst();
        assertThat(total.customers()).isEqualTo(1);
        assertThat(total.receivable()).isEqualByComparingTo("0");
        assertThat(total.totalOwed()).isEqualByComparingTo("300");
    }
}
