package com.stockflow.order.internal.service;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.order.api.FreightBudgets;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The order module's answer to fulfillment about the shipping budget per carton of order lines (VC-11; HOP-DONG-API
 * §1.9): one statement over the lines' primary key, whatever the number of cartons on the vehicle, so that checking a
 * booking against its trip's budget costs the same for one order as for a load of several. No order is loaded: the
 * budget is a fixed fact of the line, copied at conversion, and loading aggregates to read one column would cost a
 * query per order.
 */
@Component
class OrderLineFreightBudgets implements FreightBudgets {

    private final NamedParameterJdbcTemplate jdbc;

    OrderLineFreightBudgets(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, BigDecimal> perCartonBudgets(Collection<UUID> orderLineIds) {
        Set<UUID> ids = orderLineIds == null ? Set.of()
                : orderLineIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, BigDecimal> budgets = new HashMap<>();
        jdbc.query("""
                        SELECT id, freight_budget_per_carton
                          FROM ordering.order_line
                         WHERE id = ANY(CAST(:ids AS uuid[])) AND freight_budget_per_carton IS NOT NULL""",
                new MapSqlParameterSource("ids", IdLists.uuidArray(ids)),
                rs -> {
                    budgets.put(rs.getObject("id", UUID.class), rs.getBigDecimal("freight_budget_per_carton"));
                });
        return budgets;
    }
}
