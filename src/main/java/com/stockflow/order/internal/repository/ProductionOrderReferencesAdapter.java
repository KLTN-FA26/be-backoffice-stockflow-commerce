package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProductionOrder;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Plain SQL: a few columns by id, no entity worth loading for them. */
@Repository
class ProductionOrderReferencesAdapter implements ProductionOrderReferences {

    private final NamedParameterJdbcTemplate jdbc;

    ProductionOrderReferencesAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, String> orderNumbers(Collection<UUID> orderIds) {
        return labels("SELECT id, order_number AS label FROM ordering.customer_order WHERE id IN (:ids)", orderIds);
    }

    @Override
    public Map<UUID, Producer.Contact> producers(Collection<UUID> producerIds) {
        List<UUID> wanted = distinct(producerIds);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Producer.Contact> producers = new HashMap<>();
        jdbc.query("""
                        SELECT id, code, name, channel, email, contact_name, contact_phone
                          FROM ordering.producer WHERE id IN (:ids)""", Map.of("ids", wanted),
                rs -> {
                    producers.put(rs.getObject("id", UUID.class), new Producer.Contact(rs.getString("code"),
                            rs.getString("name"), rs.getString("channel"), rs.getString("email"),
                            rs.getString("contact_name"), rs.getString("contact_phone")));
                });
        return producers;
    }

    @Override
    public Map<UUID, String> productionOrderCodes(Collection<UUID> productionOrderIds) {
        return labels("SELECT id, code AS label FROM ordering.production_order WHERE id IN (:ids)",
                productionOrderIds);
    }

    @Override
    public Map<UUID, List<ProductionOrder.ReplacementRef>> replacementsOf(Collection<UUID> productionOrderIds) {
        List<UUID> wanted = distinct(productionOrderIds);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<ProductionOrder.ReplacementRef>> replacements = new HashMap<>();
        jdbc.query("""
                        SELECT replaces_production_order_id, id, code, status FROM ordering.production_order
                         WHERE replaces_production_order_id IN (:ids) AND status <> 'CANCELLED'
                         ORDER BY created_at, id""", Map.of("ids", wanted),
                rs -> {
                    replacements.computeIfAbsent(rs.getObject("replaces_production_order_id", UUID.class),
                            id -> new java.util.ArrayList<>()).add(new ProductionOrder.ReplacementRef(rs.getObject("id", UUID.class),
                            rs.getString("code"), rs.getString("status")));
                });
        return replacements;
    }

    @Override
    public Map<UUID, java.time.Instant> acceptedAt(Collection<UUID> productionOrderIds) {
        List<UUID> wanted = distinct(productionOrderIds);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<UUID, java.time.Instant> accepted = new HashMap<>();
        jdbc.query("""
                        SELECT production_order_id, max(changed_at) AS at
                          FROM ordering.production_order_status_history
                         WHERE production_order_id IN (:ids) AND to_status = 'ACCEPTED'
                         GROUP BY production_order_id""", Map.of("ids", wanted),
                rs -> {
                    accepted.put(rs.getObject("production_order_id", UUID.class),
                            rs.getTimestamp("at").toInstant());
                });
        return accepted;
    }

    @Override
    public Map<UUID, DeliveryBatchRecords.BatchWindow> batchWindows(Collection<UUID> batchIds) {
        List<UUID> wanted = distinct(batchIds);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        // The latest move first, in the order DeliveryBatchRecords.windowInForce and the handover trigger read them.
        Map<UUID, DeliveryBatchRecords.BatchWindow> windows = new HashMap<>();
        jdbc.query("""
                        SELECT b.id, b.seq, COALESCE(m.new_window_start, b.window_start) AS w_start,
                               COALESCE(m.new_window_end, b.window_end) AS w_end
                          FROM ordering.delivery_batch b
                          LEFT JOIN LATERAL (SELECT c.new_window_start, c.new_window_end
                                               FROM ordering.delivery_batch_window_change c
                                              WHERE c.delivery_batch_id = b.id
                                              ORDER BY c.changed_at DESC, c.id DESC LIMIT 1) m ON TRUE
                         WHERE b.id IN (:ids)""", Map.of("ids", wanted),
                rs -> {
                    java.sql.Date start = rs.getDate("w_start");
                    java.sql.Date end = rs.getDate("w_end");
                    windows.put(rs.getObject("id", UUID.class), new DeliveryBatchRecords.BatchWindow(rs.getInt("seq"),
                            start == null ? null : start.toLocalDate(), end == null ? null : end.toLocalDate()));
                });
        return windows;
    }

    private static List<UUID> distinct(Collection<UUID> ids) {
        return ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
    }

    private Map<UUID, String> labels(String sql, Collection<UUID> ids) {
        List<UUID> wanted = distinct(ids);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> labels = new HashMap<>();
        jdbc.query(sql, Map.of("ids", wanted),
                rs -> {
                    labels.put(rs.getObject("id", UUID.class), rs.getString("label"));
                });
        return labels;
    }
}
