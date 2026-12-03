package com.stockflow.inventory.internal.repository;

import com.stockflow.common.security.WarehouseScope;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Plain SQL over {@code inventory.inventory_items}: a list needs a few columns and one ordering, and the optional
 * filters are appended only when asked for, so no condition is bound that was not requested.
 *
 * <p>The stock (#555) is two lateral aggregates per item - its cartons in stock ({@code ix_stock_package_item}) and its
 * ledger lines ({@code ix_stock_movement_sku_time}) - limited to the warehouses asked for, so the filters and the sort
 * work on the figures the page shows. Only figures SQL can state are here; reserved, allocated and ATP are the
 * service's ({@code InventoryService.levelsOfEach}), which the list must agree with.</p>
 */
@Repository
class InventoryItemSearchAdapter implements InventoryItemSearch {

    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "sku", "i.sku",
            "onHand", "s.on_hand",
            "available", "s.available",
            "lastMovementAt", "m.last_movement_at",
            "oldestLotReceivedAt", "s.oldest_received_at");

    /**
     * The two columns of the default order (SORT-DM-0303), which {@code SortWhitelist.withDefaultUpdated()} names by
     * {@code modifiedOrCreatedAt} and {@code id}: never NULL, so no NULLS clause. The client asks for the first as
     * {@code lastModifiedAt}.
     */
    private static final Map<String, String> UPDATED_COLUMNS = Map.of(
            "modifiedOrCreatedAt", "coalesce(i.last_modified_at, i.created_at)", "id", "i.id");

    /** The stock statuses a carton may not be sold in, for {@code hasHeld}. */
    private static final String HELD_STATUSES = "('QUARANTINE','BLOCKED','DAMAGED')";

    private final NamedParameterJdbcTemplate jdbc;

    InventoryItemSearchAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Page<Row> items(Criteria criteria, Pageable pageable) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder from = new StringBuilder(" FROM inventory.inventory_items i");
        // The ledger's lateral is shown and sorted by, never filtered by: the count leaves it out.
        String moves = "";
        StringBuilder where = new StringBuilder(" WHERE TRUE");
        if (criteria.sku() != null) {
            where.append(" AND i.sku = :sku");
            params.addValue("sku", criteria.sku());
        }
        if (criteria.q() != null) {
            where.append(" AND (i.sku ILIKE :q ESCAPE '\\' OR i.barcode ILIKE :q ESCAPE '\\')");
            params.addValue("q", "%" + escapeLike(criteria.q()) + "%");
        }
        StockCriteria stock = criteria.stock();
        if (stock != null) {
            Collection<String> prefixes = stock.warehousePrefixes();
            String cartonsHere = prefixes == null ? "TRUE"
                    : WarehouseScope.locationsInSql("p.location_code", prefixes, "cartonIn", params);
            String linesHere = prefixes == null ? "TRUE"
                    : "(" + WarehouseScope.locationsInSql("ml.from_location_code", prefixes, "fromIn", params)
                    + " OR " + WarehouseScope.locationsInSql("ml.to_location_code", prefixes, "toIn", params) + ")";
            from.append(" ").append("""
                     LEFT JOIN LATERAL (
                        SELECT coalesce(sum(p.nominal_qty), 0) AS on_hand,
                               coalesce(sum(p.nominal_qty) FILTER (WHERE p.stock_status = 'AVAILABLE'), 0) AS available,
                               count(*) FILTER (WHERE p.stock_status IN %s) AS held,
                               count(DISTINCT p.lot_id) AS lot_count,
                               min(p.received_at) AS oldest_received_at
                          FROM inventory.stock_package p
                         WHERE p.inventory_item_id = i.id AND p.status = 'IN_STOCK' AND %s) s ON TRUE"""
                    .formatted(HELD_STATUSES, cartonsHere));
            moves = " " + """
                     LEFT JOIN LATERAL (
                        SELECT max(ml.occurred_at) AS last_movement_at,
                               max(ml.occurred_at) FILTER (WHERE ml.movement_type = 'PICK') AS last_outbound_at
                          FROM inventory.stock_movement ml
                         WHERE ml.sku = i.sku AND %s) m ON TRUE""".formatted(linesHere);
            if (stock.inStock() != null) {
                where.append(stock.inStock() ? " AND s.on_hand > 0" : " AND s.on_hand = 0");
            }
            if (stock.hasHeld() != null) {
                where.append(stock.hasHeld() ? " AND s.held > 0" : " AND s.held = 0");
            }
        }
        String columns = "SELECT i.id, i.sku, i.unit_of_measure, i.barcode" + (stock == null ? ""
                : ", s.lot_count, s.oldest_received_at, m.last_movement_at, m.last_outbound_at");
        params.addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        List<Row> content = jdbc.query(columns + from + moves + where + " ORDER BY " + orderBy(pageable.getSort())
                        + " LIMIT :limit OFFSET :offset",
                params, (rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("sku"),
                        rs.getString("unit_of_measure"), rs.getString("barcode"),
                        stock == null ? null : new Stock(rs.getInt("lot_count"),
                                instant(rs.getTimestamp("oldest_received_at")),
                                instant(rs.getTimestamp("last_movement_at")),
                                instant(rs.getTimestamp("last_outbound_at")))));
        // A partial page already gives the total (its offset plus its length), so the count, a second scan with the
        // same filters, runs only for a full page or an empty page past the first.
        return PageableExecutionUtils.getPage(content, pageable, () -> {
            Long total = jdbc.queryForObject("SELECT count(*)" + from + where, params, Long.class);
            return total == null ? 0 : total;
        });
    }

    @Override
    public Map<String, Map<String, Integer>> unitsByStatus(Collection<String> skus,
                                                           Collection<String> warehousePrefixes) {
        if (skus.isEmpty()) {
            return Map.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource("skus", List.copyOf(skus));
        String here = warehousePrefixes == null ? "TRUE"
                : WarehouseScope.locationsInSql("p.location_code", warehousePrefixes, "cartonIn", params);
        Map<String, Map<String, Integer>> units = new HashMap<>();
        jdbc.query("""
                        SELECT i.sku, p.stock_status, sum(p.nominal_qty) AS units
                          FROM inventory.stock_package p
                          JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                         WHERE i.sku IN (:skus) AND p.status = 'IN_STOCK' AND %s
                         GROUP BY i.sku, p.stock_status""".formatted(here), params,
                rs -> {
                    units.computeIfAbsent(rs.getString("sku"), sku -> new TreeMap<>())
                            .put(rs.getString("stock_status"), rs.getInt("units"));
                });
        return units;
    }

    @Override
    public List<String> skusWithBarcode(String barcode) {
        return jdbc.queryForList(
                "SELECT sku FROM inventory.inventory_items WHERE upper(barcode) = upper(:barcode) ORDER BY sku",
                new MapSqlParameterSource("barcode", barcode), String.class);
    }

    /** Columns come from {@link #SORT_COLUMNS} only; a property outside it never reaches SQL. */
    private static String orderBy(Sort sort) {
        List<String> orders = new ArrayList<>();
        for (Sort.Order order : sort) {
            String updated = UPDATED_COLUMNS.get(order.getProperty());
            if (updated != null) {
                orders.add(updated + (order.isAscending() ? " ASC" : " DESC"));
                continue;
            }
            String column = SORT_COLUMNS.get(order.getProperty());
            if (column == null) {
                throw new IllegalArgumentException("Not a sortable item property: " + order.getProperty());
            }
            orders.add(column + (order.isAscending() ? " ASC NULLS LAST" : " DESC NULLS LAST"));
        }
        // The id ends an order the whitelist built (it is unique); any other order ends on the SKU, which is too.
        if (sort.getOrderFor("id") == null) {
            orders.add("i.sku");
        }
        return String.join(", ", orders);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** Backslash first, or the escapes added for the other two would themselves be escaped. */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
