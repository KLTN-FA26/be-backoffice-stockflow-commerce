package com.stockflow.inventory.internal.repository;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.StockLedgerTotals;
import com.stockflow.inventory.api.StockMovementTotals;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@link StockLedgerTotals}: one statement over {@code inventory.stock_movement}, the ledger every change of stock
 * writes a line to (kltn-docs 20 BR-16) and nothing ever updates ({@code tg_stock_movement_append_only}).
 *
 * <p>A line is one whole carton and keeps no quantity (ADR-0011, V20261231000400): its units are the
 * {@code nominal_qty} of the carton it names, read through a join, so the totals stay in units for the report. How a
 * line counts - its signed sides per warehouse, and the column of each side - is {@link StockLedgerColumns}, shared
 * with the lines the summary drills down to ({@link StockLedgerLineSearch}, role screens R-1): the totals are the sums
 * of exactly those columns, before the period (opening), in it (the columns) and up to its end (closing).</p>
 *
 * <p>The period's bounds are business days in Asia/Ho_Chi_Minh, as instants: {@code [from 00:00, to + 1 00:00)}
 * Vietnam time. {@code ix_stock_movement_sku_time}, {@code ix_stock_movement_from} and {@code ix_stock_movement_to}
 * serve the SKU, warehouse and time bounds.</p>
 */
@Component
class StockLedgerTotalsAdapter implements StockLedgerTotals {

    private final NamedParameterJdbcTemplate jdbc;

    StockLedgerTotalsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public List<StockMovementTotals> movementTotals(LocalDate from, LocalDate to,
                                                    Collection<String> warehousePrefixesOrNull,
                                                    Collection<String> skusOrNull) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("The period starts after it ends: " + from + " > " + to);
        }
        Optional<Set<String>> warehouses = warehouses(warehousePrefixesOrNull);
        if (warehouses.map(Set::isEmpty).orElse(false) || (skusOrNull != null && skusOrNull.isEmpty())) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("since", OffsetDateTime.ofInstant(from.atStartOfDay(BusinessCalendar.ZONE).toInstant(),
                        ZoneOffset.UTC))
                .addValue("until", OffsetDateTime.ofInstant(to.plusDays(1).atStartOfDay(BusinessCalendar.ZONE)
                        .toInstant(), ZoneOffset.UTC));
        String skuClause = "";
        if (skusOrNull != null) {
            skuClause = "AND m.sku IN (:skus)";
            params.addValue("skus", List.copyOf(new LinkedHashSet<>(skusOrNull)));
        }
        String locationClause = "";
        String warehouseClause = "";
        if (warehouses.isPresent()) {
            locationClause = "AND (" + WarehouseScope.locationsInSql("m.from_location_code", warehouses.get(),
                    "fromPrefix", params) + " OR " + WarehouseScope.locationsInSql("m.to_location_code",
                    warehouses.get(), "toPrefix", params) + ")";
            warehouseClause = "WHERE warehouse IN (:warehouses)";
            params.addValue("warehouses", List.copyOf(warehouses.get()));
        }
        return jdbc.query(StockLedgerColumns.classified("m.occurred_at < :until " + skuClause + " " + locationClause)
                + """
                SELECT warehouse, sku,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at < :since), 0) AS opening,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'RECEIVED'), 0)
                           AS received,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'RETURNED'), 0)
                           AS returned,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'PUT_BACK'), 0)
                           AS put_back,
                       COALESCE(-SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'PICKED'), 0)
                           AS picked,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'ADJUSTED_IN'), 0)
                           AS adjusted_in,
                       COALESCE(-SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'ADJUSTED_OUT'),
                           0) AS adjusted_out,
                       COALESCE(SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'OTHER_IN'), 0)
                           AS other_in,
                       COALESCE(-SUM(delta) FILTER (WHERE occurred_at >= :since AND ledger_column = 'OTHER_OUT'), 0)
                           AS other_out,
                       COALESCE(SUM(delta), 0) AS closing
                  FROM classified
                 %s
                 GROUP BY warehouse, sku
                 ORDER BY sku, warehouse""".formatted(warehouseClause), params,
                (rs, n) -> new StockMovementTotals(rs.getString("warehouse"), rs.getString("sku"),
                        rs.getLong("opening"), rs.getLong("received"), rs.getLong("returned"),
                        rs.getLong("put_back"), rs.getLong("picked"), rs.getLong("adjusted_in"),
                        rs.getLong("adjusted_out"), rs.getLong("other_in"), rs.getLong("other_out"),
                        rs.getLong("closing")));
    }

    /**
     * The warehouses to read: those asked, cut down to the caller's own when the caller is limited to warehouses
     * (BR-SEC-002); empty when none is left. Empty optional: every warehouse.
     */
    private static Optional<Set<String>> warehouses(Collection<String> asked) {
        Optional<Set<String>> wanted = asked == null ? Optional.empty() : Optional.of(upper(asked));
        Optional<AssignedWarehouses> limited = WarehouseScope.restriction();
        if (limited.isEmpty()) {
            return wanted;
        }
        Set<String> own = upper(limited.get().prefixes());
        return Optional.of(wanted.map(set -> {
            Set<String> both = new LinkedHashSet<>(set);
            both.retainAll(own);
            return both;
        }).orElse(own));
    }

    private static Set<String> upper(Collection<String> prefixes) {
        Set<String> set = new LinkedHashSet<>();
        prefixes.stream().filter(Objects::nonNull).map(p -> p.trim().toUpperCase(Locale.ROOT))
                .filter(p -> !p.isEmpty()).forEach(set::add);
        return set;
    }
}
