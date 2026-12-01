package com.stockflow.order.internal.repository;

import com.stockflow.order.api.DeliveryBatchWindows;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** {@link DeliveryBatchWindows}: one statement over {@code ordering.delivery_batch}, whose window is the one in force. */
@Repository
class DeliveryBatchWindowsAdapter implements DeliveryBatchWindows {

    private final NamedParameterJdbcTemplate jdbc;

    DeliveryBatchWindowsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, Window> of(Collection<UUID> deliveryBatchIds) {
        if (deliveryBatchIds == null || deliveryBatchIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Window> windows = new HashMap<>();
        jdbc.query("SELECT id, seq, window_start, window_end FROM ordering.delivery_batch WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", deliveryBatchIds.stream().distinct().toList()),
                (RowCallbackHandler) rs -> windows.put(rs.getObject("id", UUID.class),
                        new Window(rs.getObject("id", UUID.class), rs.getInt("seq"),
                                rs.getObject("window_start", LocalDate.class),
                                rs.getObject("window_end", LocalDate.class))));
        return windows;
    }
}
