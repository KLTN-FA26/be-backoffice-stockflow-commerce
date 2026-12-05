package com.stockflow.reporting.internal.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** DSO of the finance overview (owner decision 2026-12-05, option A): open x days / raised, one decimal. */
class FinanceReportServiceDsoTest {

    @Test
    void openTimesDaysOverRaised() {
        assertThat(FinanceReportService.dso(new BigDecimal("600"), new BigDecimal("900"), 30))
                .isEqualByComparingTo("20.0");
        assertThat(FinanceReportService.dso(new BigDecimal("100"), new BigDecimal("300"), 31))
                .isEqualByComparingTo("10.3");
        assertThat(FinanceReportService.dso(BigDecimal.ZERO, new BigDecimal("300"), 31)).isEqualByComparingTo("0");
    }

    @Test
    void nothingRaisedHasNoDso() {
        assertThat(FinanceReportService.dso(new BigDecimal("100"), BigDecimal.ZERO, 30)).isNull();
        assertThat(FinanceReportService.dso(new BigDecimal("100"), null, 30)).isNull();
    }
}
