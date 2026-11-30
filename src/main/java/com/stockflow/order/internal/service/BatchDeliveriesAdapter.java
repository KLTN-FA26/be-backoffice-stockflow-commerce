package com.stockflow.order.internal.service;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.payment.api.BatchDeliveries;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The order module's answer to payment about when delivery batches were delivered in full (HOP-DONG-API-2 §C6 BS3),
 * and which were closed before, for a page of installments: the batches' orders found in one statement, then every order
 * worked out at once by the rule installments after delivery count from and the schedule's own state
 * ({@link DeliveryBatchService#batchDeliveriesOfOrders}). Handed to payment
 * by Spring; see {@link BatchDeliveries} for why payment does not call the order module itself.
 */
@Component
class BatchDeliveriesAdapter implements BatchDeliveries {

    /**
     * The order states whose batches the schedule shows CLOSED ({@code DeliveryBatchService.stateOf}); an order whose
     * rest was closed ({@code remainder_closed_at}) can have one in any state.
     */
    private static final String[] CLOSED_STATES = {com.stockflow.order.api.OrderStatus.CANCELLED.name(),
            com.stockflow.order.api.OrderStatus.CLOSED.name(), com.stockflow.order.api.OrderStatus.COMPLETED.name()};

    private final NamedParameterJdbcTemplate jdbc;
    private final DeliveryBatchService batches;

    BatchDeliveriesAdapter(NamedParameterJdbcTemplate jdbc, DeliveryBatchService batches) {
        this.jdbc = jdbc;
        this.batches = batches;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, BatchDelivery> of(Collection<UUID> deliveryBatchIds) {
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
        Map<UUID, BatchDelivery> found = new HashMap<>();
        batches.batchDeliveriesOfOrders(orderIds).forEach((batchId, state) -> {
            if (asked.contains(batchId)) {
                found.put(batchId, state);
            }
        });
        return found;
    }

    /**
     * {@link BatchDeliveries#closedUndelivered}, worked out only for the orders that can have a CLOSED batch: the
     * schedule shows one only for an order cancelled, closed or completed, or whose rest was closed
     * ({@code DeliveryBatchService.stateOf}). The batches' orders in those states are found in one statement, and only those are loaded and judged by the same rule
     * as {@link #of} - an open order, whatever it owes, is never loaded to build the accountant's "delivered, not
     * collected" (BE-2 re-review N-1: every open of that preset loaded every owing order of the book).
     */
    @Override
    @Transactional(readOnly = true)
    public Set<UUID> closedUndelivered(Collection<UUID> deliveryBatchIds) {
        if (deliveryBatchIds == null || deliveryBatchIds.isEmpty()) {
            return Set.of();
        }
        Set<UUID> asked = new HashSet<>(deliveryBatchIds);
        List<UUID> orderIds = jdbc.queryForList("""
                        SELECT DISTINCT k.order_id
                          FROM ordering.delivery_batch b
                          JOIN ordering.sales_contract k ON k.id = b.contract_id
                          JOIN ordering.customer_order o ON o.id = k.order_id
                         WHERE b.id = ANY(CAST(:batches AS uuid[]))
                           AND (o.status = ANY(CAST(:closed AS text[])) OR o.remainder_closed_at IS NOT NULL)""",
                new MapSqlParameterSource("batches", IdLists.uuidArray(asked)).addValue("closed", CLOSED_STATES),
                UUID.class);
        Set<UUID> closed = new HashSet<>();
        if (orderIds.isEmpty()) {
            return closed;
        }
        batches.batchDeliveriesOfOrders(orderIds).forEach((batchId, state) -> {
            if (asked.contains(batchId) && state.closed() && state.deliveredAt() == null) {
                closed.add(batchId);
            }
        });
        return closed;
    }
}
