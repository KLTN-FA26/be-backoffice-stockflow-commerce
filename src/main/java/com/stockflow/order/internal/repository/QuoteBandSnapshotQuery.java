package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The band a sent quote's carton lines were measured against (B2.3, {@code V20270420001000}), read back for the
 * price review panel (owner decision D1): per line, the snapshot on the price break at the line's proposed cartons -
 * the break with the largest {@code min_quantity} not above them, which is the one whose price the line proposes.
 * Only the floor, the suggested price and the last day of the sheet behind them: the unit cost and the markup pair
 * stored beside them are never selected.
 *
 * <p>Plain JDBC, one statement; a caller that changed the quote flushes first.</p>
 */
@Repository
public class QuoteBandSnapshotQuery {

    /** A line's frozen floor and suggested price, and the last day the cost sheet they came from was in force. */
    public record Frozen(BigDecimal floorUnitPrice, BigDecimal suggestedUnitPrice, LocalDate costValidUntil) {
    }

    private final JdbcTemplate jdbc;

    public QuoteBandSnapshotQuery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Per quote line id; a line whose break at its cartons has no snapshot is absent. */
    public Map<UUID, Frozen> atProposedCartons(UUID quoteId) {
        Map<UUID, Frozen> found = new LinkedHashMap<>();
        if (quoteId == null) {
            return found;
        }
        jdbc.query("""
                SELECT DISTINCT ON (l.id) l.id, t.floor_unit_price, t.suggested_unit_price, s.valid_until
                  FROM ordering.quote_line l
                  JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id AND t.min_quantity <= l.cartons
                  LEFT JOIN ordering.sku_cost_sheet s ON s.id = t.cost_sheet_id
                 WHERE l.quote_id = ? AND l.cartons IS NOT NULL
                 ORDER BY l.id, t.min_quantity DESC""", rs -> {
            BigDecimal floor = rs.getBigDecimal(2);
            if (floor != null) {
                Date until = rs.getDate(4);
                found.put(rs.getObject(1, UUID.class), new Frozen(floor, rs.getBigDecimal(3),
                        until == null ? null : until.toLocalDate()));
            }
        }, quoteId);
        return found;
    }
}
