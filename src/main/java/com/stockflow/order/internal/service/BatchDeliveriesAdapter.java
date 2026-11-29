package com.stockflow.order.internal.service;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.payment.api.BatchDeliveries;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The order module's answer to payment about when delivery batches were delivered in full (HOP-DONG-API-2 §C6 BS3),
 * for a page of installments: the batches' orders found in one statement, then every order worked out at once by the
 * rule installments after delivery count from ({@link DeliveryBatchService#deliveredBatchesOfOrders}). Handed to payment
 * by Spring; see {@link BatchDeliveries} for why payment does not call the order module itself.
 */
@Component
class BatchDeliveriesAdapter implements BatchDeliveries {

    private final NamedParameterJdbcTemplate jdbc;
    private final DeliveryBatchService batches;

    BatchDeliveriesAdapter(NamedParameterJdbcTemplate jdbc, DeliveryBatchService batches) {
        this.jdbc = jdbc;
        this.batches = batches;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Instant> deliveredAt(Collection<UUID> deliveryBatchIds) {
        if (deliveryBatchIds == null || deliveryBatchIds.isEmpty()) {
            return Map.of();
        }
        Set<UUID> asked = new HashSet<>(deliveryBatchIds);
        // The batches' orders: a batch belongs to a contract, the contract to its order (this module's own tables).
        List<UUID> orderIds = jdbc.queryForList("""
                        SELECT DISTINCT k.order_id
                          FROM ordering.delivery_batch b
                          JOIN ordering.sales_contract k ON k.id = b.contract_id
                         WHERE b.id = ANY(CAST(:batches AS uuid[]))""",
                new MapSqlParameterSource("batches", IdLists.uuidArray(asked)), UUID.class);
        Map<UUID, Instant> delivered = new HashMap<>();
        batches.deliveredBatchesOfOrders(orderIds).forEach((batchId, at) -> {
            if (asked.contains(batchId)) {
                delivered.put(batchId, at);
            }
        });
        return delivered;
    }
}
