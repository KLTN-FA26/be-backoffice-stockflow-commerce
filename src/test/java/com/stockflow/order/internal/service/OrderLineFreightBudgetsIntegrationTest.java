package com.stockflow.order.internal.service;

import com.stockflow.order.api.FreightBudgets;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What the order module answers fulfillment about the trip budget (VC-11; HOP-DONG-API §1.9, §4.1), over the demo
 * seed's WF-02 order lines: the budget per carton of the lines that have one, absent for the others, in one statement
 * however many lines are asked. The test writes in a transaction it rolls back.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class OrderLineFreightBudgetsIntegrationTest {

    private static final UUID LINE = DemoData.demoId("demo:wf02:order-line");
    private static final UUID OTHER_LINE = DemoData.demoId("demo:wf02b:order-line");

    @Autowired FreightBudgets budgets;
    @Autowired NamedParameterJdbcTemplate named;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @Test
    @DisplayName("VC-11: the budgets of the lines that have one, the others absent, in one statement")
    void perCartonBudgets() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.update("UPDATE ordering.order_line SET freight_budget_per_carton = 7333.3333 WHERE id = ?", LINE);
            UUID unknown = UUID.randomUUID();

            Map<UUID, BigDecimal> found = budgets.perCartonBudgets(List.of(LINE, OTHER_LINE, unknown));
            assertThat(found).containsOnlyKeys(LINE);
            assertThat(found.get(LINE)).isEqualByComparingTo("7333.3333");
            assertThat(budgets.perCartonBudgets(List.of())).isEmpty();
            assertThat(budgets.perCartonBudgets(null)).isEmpty();

            NamedParameterJdbcTemplate counted = Mockito.spy(named);
            new OrderLineFreightBudgets(counted).perCartonBudgets(List.of(LINE, OTHER_LINE, unknown,
                    UUID.randomUUID(), UUID.randomUUID()));
            verify(counted, times(1)).query(anyString(), any(SqlParameterSource.class), any(RowCallbackHandler.class));
        });
    }
}
