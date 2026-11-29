package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.DeliveryBatchRecords;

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
    public Map<UUID, String> producerNames(Collection<UUID> producerIds) {
        return labels("SELECT id, name AS label FROM ordering.producer WHERE id IN (:ids)", producerIds);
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
