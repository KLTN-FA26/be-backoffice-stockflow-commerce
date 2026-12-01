package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** VC-11: an order line's shipping budget per carton - a carton line only, never negative, fixed once placed. */
class OrderLineFreightBudgetTest {

    private static OrderLine line() {
        return new OrderLine(UUID.randomUUID(), new Sku("LY-GIAY-DEMO-12OZ-XANH"), 3000,
                new Money(new BigDecimal("1150"), Currency.getInstance("VND")), null, List.of());
    }

    @Test
    @DisplayName("A carton line keeps its budget per carton at 4 decimals; null keeps none")
    void aCartonLineKeepsItsBudget() {
        OrderLine line = line().withCartons(UUID.randomUUID(), 3, 1000);
        assertThat(line.withFreightBudgetPerCarton(null).freightBudgetPerCarton()).isNull();
        assertThat(line.withFreightBudgetPerCarton(new BigDecimal("7333.33333")).freightBudgetPerCarton())
                .hasToString("7333.3333");
        assertThat(line.withFreightBudgetPerCarton(new BigDecimal("7333.3333")).freightBudgetPerCarton())
                .as("the same figure again, as read back").hasToString("7333.3333");
        assertThat(line().withCartons(UUID.randomUUID(), 3, 1000).withFreightBudgetPerCarton(BigDecimal.ZERO)
                .freightBudgetPerCarton()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("ck_order_line_freight_budget twice: no budget on a line not in cartons, none below zero, none changed")
    void refusals() {
        assertThatThrownBy(() -> line().withFreightBudgetPerCarton(BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> line().withCartons(UUID.randomUUID(), 3, 1000)
                .withFreightBudgetPerCarton(new BigDecimal("-0.0001"))).isInstanceOf(IllegalArgumentException.class);
        OrderLine fixed = line().withCartons(UUID.randomUUID(), 3, 1000).withFreightBudgetPerCarton(BigDecimal.TEN);
        assertThatThrownBy(() -> fixed.withFreightBudgetPerCarton(BigDecimal.ONE))
                .isInstanceOf(IllegalStateException.class);
    }
}
