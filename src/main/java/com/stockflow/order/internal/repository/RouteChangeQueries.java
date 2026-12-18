package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain reads around route change requests (quote rework 18/12): the order a request's route governs, the page of the
 * changes, and the production orders a change cancelled. Values only, one statement each.
 */
@Repository
public class RouteChangeQueries {

    /** The prefix of the cancellation reason of a production order a route change cancelled, then the change's id. */
    public static final String CANCELLED_PREFIX = "ROUTE_CHANGED ";

    private final NamedParameterJdbcTemplate jdbc;

    RouteChangeQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The order the request's route governs: the latest order drawn from it, else - for a SUPPLEMENT - the order it
     * amends. Read without a lock: the caller locks it, then reads the request under its own lock.
     */
    public Optional<UUID> orderOf(UUID pricingRequestId) {
        List<UUID> found = jdbc.query("""
                SELECT o.id FROM ordering.customer_order o WHERE o.pricing_request_id = :id
                UNION ALL
                SELECT r.amends_order_id FROM ordering.pricing_request r
                 WHERE r.id = :id AND r.amends_order_id IS NOT NULL
                LIMIT 1""", new MapSqlParameterSource("id", pricingRequestId),
                (rs, i) -> rs.getObject(1, UUID.class));
        return found.stream().findFirst();
    }

    /**
     * One page of the route changes, open ones first then the latest changed (SORT-COL-0303 within each group).
     *
     * @param status null for every status
     * @param pricingRequestId null for every request
     */
    public List<UUID> page(String status, UUID pricingRequestId, int page, int size) {
        return jdbc.query("""
                SELECT c.id FROM ordering.route_change_request c
                 WHERE (CAST(:status AS varchar) IS NULL OR c.status = :status)
                   AND (CAST(:requestId AS uuid) IS NULL OR c.pricing_request_id = :requestId)
                 ORDER BY (c.status IN ('REQUESTED', 'AWAITING_APPROVAL')) DESC,
                          coalesce(c.last_modified_at, c.created_at) DESC, c.id DESC
                 LIMIT :size OFFSET :offset""", params(status, pricingRequestId)
                .addValue("size", size).addValue("offset", (long) page * size),
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    public long count(String status, UUID pricingRequestId) {
        Long n = jdbc.queryForObject("""
                SELECT count(*) FROM ordering.route_change_request c
                 WHERE (CAST(:status AS varchar) IS NULL OR c.status = :status)
                   AND (CAST(:requestId AS uuid) IS NULL OR c.pricing_request_id = :requestId)""",
                params(status, pricingRequestId), Long.class);
        return n == null ? 0 : n;
    }

    /** The production orders the change cancelled, by the reason it gave them, oldest first. */
    public List<UUID> cancelledBy(UUID changeId) {
        return jdbc.query("""
                SELECT p.id FROM ordering.production_order p
                 WHERE p.status = 'CANCELLED' AND p.cancellation_reason LIKE :prefix
                 ORDER BY p.cancelled_at, p.id""",
                new MapSqlParameterSource("prefix", CANCELLED_PREFIX + changeId + "%"),
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    private static MapSqlParameterSource params(String status, UUID pricingRequestId) {
        return new MapSqlParameterSource("status", status).addValue("requestId", pricingRequestId);
    }
}
