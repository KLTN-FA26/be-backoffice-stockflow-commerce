package com.stockflow.inventory.internal.repository;

import com.stockflow.inventory.api.ProductionCartons;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** {@link ProductionCartons}: one statement over the cartons of the production orders' lots. */
@Component
class ProductionCartonsAdapter implements ProductionCartons {

    private final NamedParameterJdbcTemplate jdbc;

    ProductionCartonsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Map<String, Integer>> awaitingPutaway(Collection<UUID> productionOrderIds) {
        Map<UUID, Map<String, Integer>> cartons = new HashMap<>();
        if (productionOrderIds.isEmpty()) {
            return cartons;
        }
        jdbc.query("""
                        SELECT l.production_order_id, l.sku, count(*) AS cartons
                          FROM inventory.stock_lot l
                          JOIN inventory.stock_package p ON p.lot_id = l.id
                         WHERE l.production_order_id IN (:productionOrders)
                           AND p.status = 'IN_STOCK' AND p.stock_status = 'INBOUND'
                         GROUP BY l.production_order_id, l.sku""",
                Map.of("productionOrders", productionOrderIds),
                rs -> {
                    cartons.computeIfAbsent(rs.getObject("production_order_id", UUID.class), key -> new HashMap<>())
                            .put(rs.getString("sku"), rs.getInt("cartons"));
                });
        return cartons;
    }
}
