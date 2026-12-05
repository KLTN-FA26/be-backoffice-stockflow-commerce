package com.stockflow.inventory.internal.repository;

import com.stockflow.common.security.WarehouseScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain SQL over the module's own ledger and cartons ({@code inventory.stock_movement}, {@code inventory.stock_package}),
 * as {@link StockPackageSearchAdapter} reads them. Read-only. See {@link ReturnOriginSearch} for the rule.
 */
@Repository
class ReturnOriginSearchAdapter implements ReturnOriginSearch {

    /**
     * The line the stay of carton {@code %1$s} in quarantine began with, at or before {@code %2$s}: the latest line into
     * QUARANTINE that is a return receipt's or came from another status - a move between quarantine areas keeps the
     * stay (a return receipt's line is QUARANTINE → QUARANTINE, so it is named on its own).
     */
    private static final String STAY_BEGAN = """
            (SELECT m.reference_type, m.reference_id, m.order_id, m.order_number, m.occurred_at
               FROM inventory.stock_movement m
              WHERE m.stock_package_id = %1$s
                AND m.to_status = 'QUARANTINE'
                AND (m.reference_type = 'GOODS_RECEIPT' OR m.from_status IS DISTINCT FROM 'QUARANTINE')
                AND m.occurred_at <= %2$s
              ORDER BY m.occurred_at DESC, m.created_at DESC
              LIMIT 1)""";

    private final NamedParameterJdbcTemplate jdbc;

    ReturnOriginSearchAdapter(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    @Override
    public Optional<ReturnEntry> currentReturnOf(UUID stockPackageId) {
        return jdbc.query("SELECT e.* FROM " + STAY_BEGAN.formatted(":carton", "now()")
                        + " e WHERE e.reference_type = 'GOODS_RECEIPT'",
                new MapSqlParameterSource("carton", stockPackageId), (rs, i) -> entry(rs)).stream().findFirst();
    }

    @Override
    public Map<UUID, ReturnEntry> ofPutawayTasks(Map<UUID, String> lpnByTask) {
        if (lpnByTask.isEmpty()) {
            return Map.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        List<String> rows = new ArrayList<>();
        int index = 0;
        for (Map.Entry<UUID, String> task : lpnByTask.entrySet()) {
            rows.add("(CAST(:task%1$d AS UUID), CAST(:lpn%1$d AS VARCHAR))".formatted(index));
            params.addValue("task" + index, task.getKey());
            params.addValue("lpn" + index, task.getValue());
            index++;
        }
        // The task's putaway line ends the stay it released; an open task's stay is still going on.
        String anchor = """
                COALESCE((SELECT min(a.occurred_at) FROM inventory.stock_movement a
                           WHERE a.reference_type = 'PUTAWAY_TASK' AND a.reference_id = t.task_id
                             AND a.stock_package_id = p.id), now())""";
        String sql = "SELECT t.task_id, e.* FROM (VALUES " + String.join(", ", rows) + ") AS t(task_id, lpn)"
                + " JOIN inventory.stock_package p ON p.lpn = t.lpn"
                + " CROSS JOIN LATERAL " + STAY_BEGAN.formatted("p.id", anchor) + " e"
                + " WHERE e.reference_type = 'GOODS_RECEIPT'";
        Map<UUID, ReturnEntry> found = new HashMap<>();
        jdbc.query(sql, params, rs -> {
            found.put(rs.getObject("task_id", UUID.class), entry(rs));
        });
        return found;
    }

    @Override
    public List<QuarantinedReturn> quarantinedReturns(Collection<String> warehousePrefixes, String warehousePrefix) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        // A text block closed on its last line keeps no indentation: the clause starts at WHERE, so it is joined
        // to the lateral's alias with a space (") e WHERE"), never glued to it.
        StringBuilder where = new StringBuilder("""
                WHERE p.status = 'IN_STOCK' AND p.stock_status = 'QUARANTINE'
                  AND e.reference_type = 'GOODS_RECEIPT'""");
        if (warehousePrefixes != null) {
            where.append(" AND ").append(WarehouseScope.locationsInSql("p.location_code", warehousePrefixes,
                    "warehouse", params));
        }
        if (warehousePrefix != null) {
            where.append(" AND ").append(WarehouseScope.locationsInSql("p.location_code", List.of(warehousePrefix),
                    "oneWarehouse", params));
        }
        String sql = """
                SELECT p.id AS stock_package_id, p.lpn, i.sku, l.lot_number, p.nominal_qty, p.location_code,
                       p.return_ownership,
                       EXISTS (SELECT 1 FROM inventory.stock_adjustment a
                                WHERE a.stock_package_id = p.id AND a.status = 'PENDING_APPROVAL') AS write_off_pending,
                       e.*
                  FROM inventory.stock_package p
                  JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                  LEFT JOIN inventory.stock_lot l ON l.id = p.lot_id
                  CROSS JOIN LATERAL\s""" + STAY_BEGAN.formatted("p.id", "now()") + " e " + where
                + " ORDER BY coalesce(p.last_modified_at, p.created_at) DESC, p.id DESC";
        return jdbc.query(sql, params, (rs, i) -> new QuarantinedReturn(rs.getObject("stock_package_id", UUID.class),
                rs.getString("lpn"), rs.getString("sku"), rs.getString("lot_number"), rs.getInt("nominal_qty"),
                rs.getString("location_code"), rs.getString("return_ownership"), rs.getBoolean("write_off_pending"),
                entry(rs)));
    }

    private static ReturnEntry entry(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("occurred_at");
        return new ReturnEntry(rs.getObject("reference_id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("order_number"), at == null ? null : at.toInstant());
    }
}
