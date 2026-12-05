package com.stockflow.order.internal.repository;

import com.stockflow.payment.api.InstallmentOrders.DeliveryBatchLabel;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@code InstallmentOrders.deliveryBatchLabels}: one statement over the order module's own schema - the batch, its
 * contract and the contract's order - for any number of batches. The window is the one in force, as
 * {@link DeliveryBatchWindowsAdapter} reads it.
 */
@Repository
public class DeliveryBatchLabelsQuery {

    private final NamedParameterJdbcTemplate jdbc;

    DeliveryBatchLabelsQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<UUID, DeliveryBatchLabel> of(Collection<UUID> deliveryBatchIds) {
        if (deliveryBatchIds == null || deliveryBatchIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, DeliveryBatchLabel> labels = new HashMap<>();
        jdbc.query("""
                SELECT b.id, b.seq, b.window_start, b.window_end, o.id AS order_id, o.order_number
                  FROM ordering.delivery_batch b
                  JOIN ordering.sales_contract c ON c.id = b.contract_id
                  JOIN ordering.customer_order o ON o.id = c.order_id
                 WHERE b.id IN (:ids)""",
                new MapSqlParameterSource("ids", deliveryBatchIds.stream().distinct().toList()),
                (RowCallbackHandler) rs -> labels.put(rs.getObject("id", UUID.class),
                        new DeliveryBatchLabel(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                                rs.getString("order_number"), rs.getInt("seq"),
                                rs.getObject("window_start", LocalDate.class),
                                rs.getObject("window_end", LocalDate.class))));
        return labels;
    }
}
