package com.stockflow.inventory.internal.repository;

import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.StockLedgerLines;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The ledger lines that changed one warehouse's stock of one SKU over a period, each with the column it counts into
 * ({@link StockLedgerColumns}, the classification the totals use): the stock summary's drill-down (role screens R-1).
 * Two statements, a count and a page, whatever the page holds. The location condition is the totals' own
 * ({@code ix_stock_movement_sku_time} narrows by SKU and time, the warehouse prefix by LIKE on either side).
 */
@Repository
public class StockLedgerLineSearch {

    private final NamedParameterJdbcTemplate jdbc;

    StockLedgerLineSearch(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** How many lines changed the warehouse: {@code since} inclusive, {@code until} exclusive. */
    public long count(String warehousePrefix, String sku, Instant since, Instant until) {
        MapSqlParameterSource params = params(warehousePrefix, sku, since, until);
        Long count = jdbc.queryForObject(StockLedgerColumns.classified(where(params)) + """
                SELECT count(*) FROM classified WHERE warehouse = :warehouse""", params, Long.class);
        return count == null ? 0 : count;
    }

    /** One page of them, oldest first (the id breaks a tie of two lines in the same instant). */
    public List<StockLedgerLines.Line> page(String warehousePrefix, String sku, Instant since, Instant until,
                                            long offset, int limit) {
        MapSqlParameterSource params = params(warehousePrefix, sku, since, until)
                .addValue("offset", offset).addValue("limit", limit);
        return jdbc.query(StockLedgerColumns.classified(where(params)) + """
                SELECT id, occurred_at, ledger_column, movement_type, lpn, abs(delta) AS units, from_location_code,
                       to_location_code, reference_type, reference_id, order_id, order_number
                  FROM classified
                 WHERE warehouse = :warehouse
                 ORDER BY occurred_at, id
                 LIMIT :limit OFFSET :offset""", params, (rs, n) -> new StockLedgerLines.Line(
                rs.getObject("id", UUID.class), rs.getTimestamp("occurred_at").toInstant(),
                StockLedgerLines.Column.valueOf(rs.getString("ledger_column")), rs.getString("movement_type"),
                rs.getString("lpn"), rs.getInt("units"), rs.getString("from_location_code"),
                rs.getString("to_location_code"), rs.getString("reference_type"),
                rs.getObject("reference_id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("order_number")));
    }

    private static MapSqlParameterSource params(String warehousePrefix, String sku, Instant since, Instant until) {
        return new MapSqlParameterSource()
                .addValue("warehouse", warehousePrefix.toUpperCase(Locale.ROOT))
                .addValue("sku", sku)
                .addValue("since", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .addValue("until", OffsetDateTime.ofInstant(until, ZoneOffset.UTC));
    }

    /** The SKU's lines of the period with either side in the warehouse; the sides are told apart afterwards. */
    private static String where(MapSqlParameterSource params) {
        List<String> warehouse = List.of((String) params.getValue("warehouse"));
        return "m.sku = :sku AND m.occurred_at >= :since AND m.occurred_at < :until AND ("
                + WarehouseScope.locationsInSql("m.from_location_code", warehouse, "fromPrefix", params)
                + " OR " + WarehouseScope.locationsInSql("m.to_location_code", warehouse, "toPrefix", params) + ")";
    }
}
