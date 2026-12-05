package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.fulfillment.api.VehicleCosts;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link VehicleCosts} over {@code fulfillment.dispatch_load} and its active manifest
 * ({@code dispatch_load_shipment}): one statement for the totals, one for a page of trips with their orders and
 * outcome.
 */
@Component
class VehicleCostsAdapter implements VehicleCosts {

    /** Handed over in the period; CANCELLED loads never have {@code dispatched_at}. */
    private static final String HANDED_OVER = "l.dispatched_at >= :from AND l.dispatched_at < :to";

    private final NamedParameterJdbcTemplate jdbc;

    VehicleCostsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Totals totals(Instant from, Instant to) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(l.booked_price), 0) AS amount, COUNT(*) AS trips "
                + "FROM fulfillment.dispatch_load l WHERE " + HANDED_OVER, period(from, to),
                (rs, n) -> new Totals(rs.getBigDecimal("amount"), rs.getLong("trips")));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<Trip> trips(Instant from, Instant to, int page, int size) {
        Pageable pageable = Pages.of(page, size);
        MapSqlParameterSource params = period(from, to);
        long total = Objects.requireNonNull(jdbc.queryForObject(
                "SELECT COUNT(*) FROM fulfillment.dispatch_load l WHERE " + HANDED_OVER, params, Long.class));
        if (total == 0) {
            return PageResponse.empty(pageable.getPageNumber(), pageable.getPageSize());
        }
        params.addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        List<Trip> trips = jdbc.query("""
                SELECT l.id, l.code, l.dispatched_at, l.vehicle_plate, l.driver_name, l.driver_phone, l.booked_price,
                       CASE WHEN bool_or(s.status IN ('DELIVERY_FAILED', 'RETURNED')) THEN 'DELIVERY_FAILED'
                            WHEN count(s.id) > 0 AND bool_and(s.status = 'DELIVERED') THEN 'DELIVERED'
                            ELSE 'IN_TRANSIT' END AS result,
                       array_remove(array_agg(DISTINCT s.order_id), NULL) AS order_ids
                  FROM fulfillment.dispatch_load l
                  LEFT JOIN fulfillment.dispatch_load_shipment m ON m.load_id = l.id AND m.active
                  LEFT JOIN fulfillment.shipment s ON s.id = m.shipment_id
                 WHERE %s
                 GROUP BY l.id
                 ORDER BY l.dispatched_at DESC, l.id DESC
                 LIMIT :limit OFFSET :offset""".formatted(HANDED_OVER), params,
                (rs, n) -> new Trip(rs.getObject("id", UUID.class), rs.getString("code"),
                        rs.getTimestamp("dispatched_at").toInstant(), rs.getString("vehicle_plate"),
                        rs.getString("driver_name"), rs.getString("driver_phone"), rs.getBigDecimal("booked_price"),
                        rs.getString("result"), uuids(rs.getArray("order_ids"))));
        return PageResponse.of(trips, pageable.getPageNumber(), pageable.getPageSize(), total);
    }

    private static MapSqlParameterSource period(Instant from, Instant to) {
        return new MapSqlParameterSource("from", Timestamp.from(Objects.requireNonNull(from, "from")))
                .addValue("to", Timestamp.from(Objects.requireNonNull(to, "to")));
    }

    private static List<UUID> uuids(Array array) throws java.sql.SQLException {
        if (array == null) {
            return List.of();
        }
        return Arrays.stream((Object[]) array.getArray()).map(UUID.class::cast).sorted().toList();
    }
}
