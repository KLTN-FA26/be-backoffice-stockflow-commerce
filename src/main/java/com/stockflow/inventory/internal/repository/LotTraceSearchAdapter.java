package com.stockflow.inventory.internal.repository;

import com.stockflow.inventory.internal.domain.LotTrace;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link LotTraceSearch} in SQL. Conditions are appended only for the filters given: an absent filter is no
 * condition at all rather than a {@code :param IS NULL} test, which PostgreSQL cannot type for a null parameter.
 * Every value is a bound parameter; only fixed fragments are concatenated.
 */
@Repository
class LotTraceSearchAdapter implements LotTraceSearch {

    /**
     * A carton ({@code si}) a live allocation names: its units are held. There is no counter of held units any more
     * (ADR-0011, V20261231000600); the allocation is the record.
     */
    private static final String HELD =
            "EXISTS (SELECT 1 FROM inventory.stock_reservation r WHERE r.stock_package_id = si.id AND r.status = 'HELD')";

    /** The warehouse prefix of a location code ({@code HCM} in {@code HCM-A01-2-B}). */
    private static final String PREFIX = "split_part(%s, '-', 1)";

    private final NamedParameterJdbcTemplate jdbc;

    LotTraceSearchAdapter(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    @Override
    public long countLots(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        Long count = jdbc.queryForObject("SELECT count(*) FROM inventory.stock_lot l WHERE " + where(filter, params),
                params, Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public List<LotTrace.Summary> lots(Filter filter, long offset, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("offset", offset).addValue("limit", limit);
        String sql = summarySelect(filter.warehouses(), params) + " WHERE " + where(filter, params)
                + " ORDER BY coalesce(l.last_modified_at, l.created_at) DESC, l.id DESC LIMIT :limit OFFSET :offset";
        return jdbc.query(sql, params, (rs, i) -> summary(rs));
    }

    @Override
    public Optional<LotTrace.Summary> lot(UUID lotId, Set<String> warehouses) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId);
        StringBuilder where = new StringBuilder("l.id = :lotId");
        if (!warehouses.isEmpty()) {
            where.append(" AND ").append(wasIn(warehouses, params));
        }
        return jdbc.query(summarySelect(warehouses, params) + " WHERE " + where, params, (rs, i) -> summary(rs))
                .stream().findFirst();
    }

    @Override
    public List<LotTrace.Balance> balances(UUID lotId, Set<String> warehouses) {
        // One constant statement, the warehouse filter bound as an array (null: every warehouse), so nothing is
        // concatenated into the SQL.
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId)
                .addValue("warehouses", warehouses.isEmpty() ? null : warehouses.toArray(String[]::new),
                        java.sql.Types.ARRAY);
        String sql = """
                SELECT si.location_code, si.stock_status AS status, sum(si.nominal_qty) AS on_hand,
                       COALESCE(sum(si.nominal_qty) FILTER (WHERE EXISTS (
                           SELECT 1 FROM inventory.stock_reservation r
                            WHERE r.stock_package_id = si.id AND r.status = 'HELD')), 0) AS held
                  FROM inventory.stock_package si
                 WHERE si.lot_id = :lotId AND si.status = 'IN_STOCK'
                   AND (CAST(:warehouses AS text[]) IS NULL
                        OR split_part(si.location_code, '-', 1) = ANY (CAST(:warehouses AS text[])))
                 GROUP BY si.location_code, si.stock_status
                 ORDER BY si.location_code, si.stock_status""";
        return jdbc.query(sql, params, (rs, i) -> new LotTrace.Balance(rs.getString("location_code"),
                rs.getString("status"), rs.getInt("on_hand"), rs.getInt("held")));
    }

    @Override
    public List<LotTrace.Hold> holds(UUID lotId, Set<String> warehouses) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId);
        String sql = """
                SELECT r.id, r.order_id, r.order_number, r.allocated_from_id, si.location_code,
                       r.cartons * r.units_per_carton AS quantity,
                       r.status, r.reserved_at, r.closed_at
                  FROM inventory.stock_reservation r
                  JOIN inventory.stock_package si ON si.id = r.stock_package_id
                 WHERE si.lot_id = :lotId""" + inWarehouses("si.location_code", warehouses, params)
                + " ORDER BY r.reserved_at, r.id";
        return jdbc.query(sql, params, (rs, i) -> new LotTrace.Hold(uuid(rs, "id"), uuid(rs, "order_id"),
                rs.getString("order_number"), uuid(rs, "allocated_from_id"), rs.getString("location_code"),
                rs.getInt("quantity"), rs.getString("status"), instant(rs, "reserved_at"), instant(rs, "closed_at")));
    }

    @Override
    public List<LotTrace.OrderLeg> orders(UUID lotId, Set<String> warehouses) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId);
        String sql = """
                SELECT m.order_id, max(m.order_number) AS order_number,
                       sum(CASE WHEN m.movement_type IN ('PICK', 'CONSUMPTION') THEN p.nominal_qty ELSE 0 END) AS picked,
                       sum(CASE WHEN m.movement_type = 'PUT_BACK' THEN p.nominal_qty ELSE 0 END) AS put_back,
                       min(m.occurred_at) AS first_at, max(m.occurred_at) AS last_at
                  FROM inventory.stock_movement m
                  JOIN inventory.stock_package p ON p.id = m.stock_package_id
                 WHERE m.lot_id = :lotId AND m.order_id IS NOT NULL""" + movementIn(warehouses, params)
                + " GROUP BY m.order_id ORDER BY min(m.occurred_at), m.order_id";
        return jdbc.query(sql, params, (rs, i) -> new LotTrace.OrderLeg(uuid(rs, "order_id"),
                rs.getString("order_number"), rs.getLong("picked"),
                rs.getLong("put_back"), instant(rs, "first_at"), instant(rs, "last_at")));
    }

    @Override
    public long countMovements(UUID lotId, Set<String> warehouses, Instant from, Instant to,
                               boolean hideCountedSlots) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId);
        Long count = jdbc.queryForObject("SELECT count(*) FROM inventory.stock_movement m WHERE m.lot_id = :lotId"
                + movementIn(warehouses, params) + window(from, to, params) + outsideCountedSlots(hideCountedSlots),
                params, Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public List<LotTrace.Movement> movements(UUID lotId, Set<String> warehouses, Instant from, Instant to,
                                             long offset, int limit, boolean hideCountedSlots) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("lotId", lotId)
                .addValue("offset", offset).addValue("limit", limit);
        String sql = """
                SELECT m.id, m.movement_type, m.from_location_code, m.to_location_code, p.nominal_qty AS quantity,
                       m.from_status,
                       m.to_status, m.reference_type, m.reference_id, m.order_id, m.order_number, m.actor_id,
                       m.occurred_at, m.reason
                  FROM inventory.stock_movement m
                  JOIN inventory.stock_package p ON p.id = m.stock_package_id
                 WHERE m.lot_id = :lotId""" + movementIn(warehouses, params) + window(from, to, params)
                + outsideCountedSlots(hideCountedSlots) + " ORDER BY m.occurred_at, m.id LIMIT :limit OFFSET :offset";
        return jdbc.query(sql, params, (rs, i) -> new LotTrace.Movement(uuid(rs, "id"), rs.getString("movement_type"),
                rs.getString("from_location_code"), rs.getString("to_location_code"), rs.getInt("quantity"),
                rs.getString("from_status"), rs.getString("to_status"), rs.getString("reference_type"),
                uuid(rs, "reference_id"), uuid(rs, "order_id"), rs.getString("order_number"), uuid(rs, "actor_id"),
                instant(rs, "occurred_at"),
                rs.getString("reason")));
    }

    // ------------------------------------------------------------------ SQL fragments

    /**
     * The lot with its receipt quantity and current balance, narrowed to {@code warehouses}, in units: a carton in
     * stock is its count ({@code nominal_qty}). {@code available} is what {@code StockPackage.unitsAvailable()} means,
     * summed: the AVAILABLE cartons no order holds.
     */
    private static String summarySelect(Set<String> warehouses, MapSqlParameterSource params) {
        String cartons = inWarehouses("si.location_code", warehouses, params);
        String receipts = inWarehouses("m.to_location_code", warehouses, params);
        return """
                SELECT l.id, l.sku, l.lot_number, l.received_at, l.origin_type,
                       l.warehouse_id, l.production_order_id, l.production_order_code,
                       COALESCE((SELECT sum(p.nominal_qty) FROM inventory.stock_movement m
                                    JOIN inventory.stock_package p ON p.id = m.stock_package_id
                                  WHERE m.lot_id = l.id AND m.movement_type = 'RECEIPT'""" + receipts + "), 0) AS received,"
                + """
                       COALESCE((SELECT sum(si.nominal_qty) FROM inventory.stock_package si
                                  WHERE si.lot_id = l.id AND si.status = 'IN_STOCK'""" + cartons
                + "), 0) AS on_hand,"
                + """
                       COALESCE((SELECT sum(si.nominal_qty) FROM inventory.stock_package si
                                  WHERE si.lot_id = l.id AND si.stock_status = 'AVAILABLE' AND NOT\s""" + HELD + cartons
                + "), 0) AS available,"
                + """
                       COALESCE((SELECT sum(si.nominal_qty) FROM inventory.stock_package si
                                  WHERE si.lot_id = l.id AND\s""" + HELD + cartons
                + "), 0) AS held FROM inventory.stock_lot l";
    }

    private static String where(Filter filter, MapSqlParameterSource params) {
        List<String> conditions = new ArrayList<>(List.of("TRUE"));
        if (filter.sku() != null) {
            conditions.add("l.sku = :sku");
            params.addValue("sku", filter.sku());
        }
        if (filter.lotNumber() != null) {
            conditions.add("l.lot_number = :lotNumber");
            params.addValue("lotNumber", filter.lotNumber());
        }
        if (filter.from() != null || filter.to() != null) {
            // Moved inside the window - and, when warehouses are given, inside them.
            conditions.add("EXISTS (SELECT 1 FROM inventory.stock_movement m WHERE m.lot_id = l.id"
                    + movementIn(filter.warehouses(), params) + window(filter.from(), filter.to(), params) + ")");
        } else if (!filter.warehouses().isEmpty()) {
            conditions.add(wasIn(filter.warehouses(), params));
        }
        if (filter.orderId() != null) {
            conditions.add(servedOrder(filter.warehouses(), params));
            params.addValue("orderId", filter.orderId());
        }
        return String.join(" AND ", conditions);
    }

    /**
     * The lot was held for the order - an allocation of the order on one of its cartons, live or closed, the trace's
     * own "holds" - or moved for it - a ledger line naming the order, a pick or a put-back, the trace's "orders" - inside
     * {@code warehouses}. Both are this module's rows ({@code stock_reservation.order_id},
     * {@code stock_movement.order_id}, each indexed), so the lot list filters by order without asking the order module
     * (role screens L-1). A hold on the SKU with no carton yet names no lot and lists none.
     */
    private static String servedOrder(Set<String> warehouses, MapSqlParameterSource params) {
        return "l.id IN (SELECT si.lot_id FROM inventory.stock_reservation r"
                + " JOIN inventory.stock_package si ON si.id = r.stock_package_id"
                + " WHERE r.order_id = :orderId AND si.lot_id IS NOT NULL"
                + inWarehouses("si.location_code", warehouses, params)
                + " UNION SELECT m.lot_id FROM inventory.stock_movement m"
                + " WHERE m.order_id = :orderId AND m.lot_id IS NOT NULL" + movementIn(warehouses, params) + ")";
    }

    /** The lot has a carton, or a ledger line naming a location, in one of {@code warehouses}. */
    private static String wasIn(Set<String> warehouses, MapSqlParameterSource params) {
        params.addValue("warehouses", warehouses);
        return "(EXISTS (SELECT 1 FROM inventory.stock_package si WHERE si.lot_id = l.id AND "
                + PREFIX.formatted("si.location_code") + " IN (:warehouses))"
                + " OR EXISTS (SELECT 1 FROM inventory.stock_movement m WHERE m.lot_id = l.id"
                + movementIn(warehouses, params) + "))";
    }

    private static String inWarehouses(String column, Set<String> warehouses, MapSqlParameterSource params) {
        if (warehouses.isEmpty()) {
            return "";
        }
        params.addValue("warehouses", warehouses);
        return " AND " + PREFIX.formatted(column) + " IN (:warehouses)";
    }

    /** A ledger line is in a warehouse when either side of it is. */
    private static String movementIn(Set<String> warehouses, MapSqlParameterSource params) {
        if (warehouses.isEmpty()) {
            return "";
        }
        params.addValue("warehouses", warehouses);
        return " AND (" + PREFIX.formatted("m.from_location_code") + " IN (:warehouses) OR "
                + PREFIX.formatted("m.to_location_code") + " IN (:warehouses))";
    }

    /** A ledger line of a slot a count holds is not for a counter: summed, a slot's lines are its books. */
    private static String outsideCountedSlots(boolean hide) {
        return hide ? " AND NOT " + CountBusy.movementInBusySlot("m") : "";
    }

    private static String window(Instant from, Instant to, MapSqlParameterSource params) {
        StringBuilder sql = new StringBuilder();
        if (from != null) {
            sql.append(" AND m.occurred_at >= :from");
            params.addValue("from", Timestamp.from(from));
        }
        if (to != null) {
            sql.append(" AND m.occurred_at < :to");
            params.addValue("to", Timestamp.from(to));
        }
        return sql.toString();
    }

    private static LotTrace.Summary summary(ResultSet rs) throws SQLException {
        return new LotTrace.Summary(uuid(rs, "id"), rs.getString("sku"), rs.getString("lot_number"), instant(rs, "received_at"), rs.getString("origin_type"),
                uuid(rs, "warehouse_id"), rs.getLong("received"), rs.getLong("on_hand"), rs.getLong("available"),
                rs.getLong("held"), uuid(rs, "production_order_id"), rs.getString("production_order_code"));
    }

    private static UUID uuid(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, UUID.class);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
