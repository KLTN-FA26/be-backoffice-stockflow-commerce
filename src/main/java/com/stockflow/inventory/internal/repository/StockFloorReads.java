package com.stockflow.inventory.internal.repository;

import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.InventoryFloorQueries.CountCard;
import com.stockflow.inventory.api.InventoryFloorQueries.Shift;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The plain-SQL reads of the warehouse floor dashboard over {@code inventory}: one statement each, a count's lines
 * tallied in the database.
 */
@Repository
public class StockFloorReads {

    private static final String ASSIGNED = """
              FROM inventory.cycle_count c
             WHERE c.assigned_user_id = :user AND c.warehouse_id = :warehouse
               AND c.status IN ('PLANNED', 'IN_PROGRESS')""";

    private final NamedParameterJdbcTemplate jdbc;

    StockFloorReads(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The open counts assigned to {@code userId} in {@code warehouseId}: in progress first, then by planned day. */
    public List<CountCard> countsAssignedTo(UUID userId, UUID warehouseId, int limit) {
        return jdbc.query("""
                SELECT c.id, c.count_number, c.status, c.trigger_type, c.is_blind, c.planned_date, c.started_at,
                       (SELECT count(*) FROM inventory.cycle_count_line l WHERE l.cycle_count_id = c.id) AS cartons,
                       (SELECT count(*) FROM inventory.cycle_count_line l
                         WHERE l.cycle_count_id = c.id AND l.found IS NOT NULL) AS counted,
                       (SELECT count(*) FROM inventory.cycle_count_line l
                         WHERE l.cycle_count_id = c.id AND l.recount_required) AS recounts""" + ASSIGNED + """

                 ORDER BY c.status = 'IN_PROGRESS' DESC, c.planned_date NULLS LAST, c.created_at, c.id
                 LIMIT :limit""", params(userId, warehouseId).addValue("limit", limit),
                (rs, n) -> new CountCard(rs.getObject("id", UUID.class), rs.getString("count_number"),
                        rs.getString("status"), rs.getString("trigger_type"), rs.getBoolean("is_blind"),
                        rs.getObject("planned_date", LocalDate.class), instant(rs.getTimestamp("started_at")),
                        rs.getInt("cartons"), rs.getInt("counted"), rs.getInt("recounts")));
    }

    public long countAssignedTo(UUID userId, UUID warehouseId) {
        Long count = jdbc.queryForObject("SELECT count(*)" + ASSIGNED, params(userId, warehouseId), Long.class);
        return count == null ? 0 : count;
    }

    /**
     * {@code userId}'s cartons over [from, to) in the warehouse of {@code warehousePrefix}, from the stock ledger (one
     * line is one carton) and the count lines they counted.
     */
    public Shift shiftOf(UUID userId, UUID warehouseId, String warehousePrefix, Instant from, Instant to) {
        MapSqlParameterSource params = params(userId, warehouseId).addValue("from", Timestamp.from(from))
                .addValue("to", Timestamp.from(to));
        String inWarehouse = WarehouseScope.locationsInSql("COALESCE(m.to_location_code, m.from_location_code)",
                List.of(warehousePrefix), "wh", params);
        String moves = "FROM inventory.stock_movement m WHERE m.actor_id = :user AND m.occurred_at >= :from"
                + " AND m.occurred_at < :to AND " + inWarehouse;
        return jdbc.queryForObject("""
                SELECT
                  (SELECT count(*) %1$s AND m.movement_type = 'RECEIPT' AND m.reference_type = 'GOODS_RECEIPT_LINE')
                    AS received,
                  (SELECT count(*) %1$s AND m.reference_type = 'GOODS_RECEIPT') AS returned,
                  (SELECT count(*) %1$s AND m.reference_type = 'PUTAWAY_TASK') AS put_away,
                  (SELECT count(*) FROM inventory.cycle_count_line l JOIN inventory.cycle_count c
                       ON c.id = l.cycle_count_id
                    WHERE c.warehouse_id = :warehouse AND l.counted_by = :user
                      AND l.counted_at >= :from AND l.counted_at < :to) AS counted""".formatted(moves), params,
                (rs, n) -> new Shift(rs.getLong("received"), rs.getLong("returned"), rs.getLong("put_away"),
                        rs.getLong("counted")));
    }

    private static MapSqlParameterSource params(UUID userId, UUID warehouseId) {
        return new MapSqlParameterSource("user", userId).addValue("warehouse", warehouseId);
    }

    private static Instant instant(Timestamp at) {
        return at == null ? null : at.toInstant();
    }
}
