package com.stockflow.order.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** B3.2: the margin on the price the margins card shows. */
class CustomerSalesHistoryServiceTest {

    @Test
    @DisplayName("Margin on price = (price - cost) x 100 / price, two decimals half up; none without a cost")
    void marginOnPrice() {
        assertThat(CustomerSalesHistoryService.marginOnPrice(new BigDecimal("1300"), new BigDecimal("733")))
                .isEqualByComparingTo("43.62");
        assertThat(CustomerSalesHistoryService.marginOnPrice(new BigDecimal("1000"), new BigDecimal("1100")))
                .isEqualByComparingTo("-10.00");
        assertThat(CustomerSalesHistoryService.marginOnPrice(new BigDecimal("1300"), null)).isNull();
        assertThat(CustomerSalesHistoryService.marginOnPrice(null, new BigDecimal("733"))).isNull();
    }
}
