package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the pricing request screens read beside the requests themselves (and the client key a confirmation writes) (quote rework 18/12, HOP-DONG-API §2-§4), one
 * statement per kind of fact whatever the number of requests: the page of a queue, its status counts, the live quote of
 * each request, the chain of revisions, the earlier requests whose costs may be reused and the coordinator's last route
 * for a customer's SKUs. Reads only {@code ordering}: customer names and the like come through their modules' api.
 */
@Repository
public class PricingRequestQueries {

    /**
     * The filters of a queue.
     *
     * @param customerIds only these customers - a Sales Staff's reach; null for every customer. An empty set names nobody
     *                    and answers an empty page without a query (the {@code Specs.eq} trap)
     * @param search      part of the request number; with {@code searchCustomerIds} also the customers whose name
     *                    matched
     */
    public record Criteria(Set<String> statuses, Boolean overdue, UUID customerId, Set<UUID> customerIds,
                           String search, Set<UUID> searchCustomerIds, Instant now) {
    }

    /** A page of request ids in the order asked, and how many match. */
    public record IdPage(List<UUID> ids, long total) {
    }

    /** The live quote of a request: the one not cancelled before it was ever sent. */
    public record LiveQuote(UUID pricingRequestId, UUID quoteId, String quoteNumber, String status, long version) {
    }

    /** One revision of a root, oldest first. */
    public record Revision(UUID id, int revisionNo, String status, Instant confirmedAt) {
    }

    /** The coordinator's latest route of the customer giving one of the SKUs a producer. */
    public record LastRoute(UUID requestId, String requestNumber, UUID warehouseId, Map<String, UUID> producerBySku) {
    }

    /** Sort keys the list takes ({@code field,asc|desc}); anything else is refused by the caller. */
    public static final Map<String, String> SORTS = Map.of(
            "confirmedAt", "r.confirmed_at",
            "dueAt", "CASE r.status WHEN 'AWAITING_ROUTE' THEN r.route_due_at WHEN 'AWAITING_COST' THEN r.cost_due_at END",
            "requestNumber", "r.request_number, r.revision_no");

    private static final String UPDATED_FIRST = "COALESCE(r.last_modified_at, r.created_at) DESC, r.id DESC";

    private static final String OVERDUE = "((r.status = 'AWAITING_ROUTE' AND r.route_due_at < :now) "
            + "OR (r.status = 'AWAITING_COST' AND r.cost_due_at < :now))";

    private final NamedParameterJdbcTemplate jdbc;

    public PricingRequestQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One page of the queue: the default order is the request changed last first (SORT-COL-0303).
     *
     * @param orderBy one of {@link #SORTS}' values with its direction, or null for the default
     */
    public IdPage search(Criteria criteria, String orderBy, int page, int size) {
        if (criteria.customerIds() != null && criteria.customerIds().isEmpty()) {
            return new IdPage(List.of(), 0);
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = where(criteria, params);
        Long total = jdbc.queryForObject("SELECT count(*) FROM ordering.pricing_request r" + where, params, Long.class);
        params.addValue("limit", size).addValue("offset", (long) page * size);
        List<UUID> ids = jdbc.query("SELECT r.id FROM ordering.pricing_request r" + where + " ORDER BY "
                        + (orderBy == null ? UPDATED_FIRST : orderBy + ", r.id DESC") + " LIMIT :limit OFFSET :offset",
                params, (rs, n) -> rs.getObject(1, UUID.class));
        return new IdPage(ids, total == null ? 0 : total);
    }

    /** How many requests of the queue stand in each status, and how many are overdue. */
    public Map<String, Long> statusCounts(Criteria criteria) {
        Map<String, Long> counts = new LinkedHashMap<>();
        if (criteria.customerIds() != null && criteria.customerIds().isEmpty()) {
            return counts;
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = where(criteria, params);
        params.addValue("now", java.sql.Timestamp.from(criteria.now()));
        jdbc.query("SELECT r.status, count(*), count(*) FILTER (WHERE " + OVERDUE + ") FROM ordering.pricing_request r"
                + where + " GROUP BY r.status", params, rs -> {
                    counts.put(rs.getString(1), rs.getLong(2));
                    counts.merge("overdue", rs.getLong(3), Long::sum);
                });
        return counts;
    }

    private static String where(Criteria c, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder(" WHERE TRUE");
        params.addValue("now", java.sql.Timestamp.from(c.now()));
        if (c.statuses() != null && !c.statuses().isEmpty()) {
            where.append(" AND r.status IN (:statuses)");
            params.addValue("statuses", c.statuses());
        }
        if (Boolean.TRUE.equals(c.overdue())) {
            where.append(" AND ").append(OVERDUE);
        } else if (Boolean.FALSE.equals(c.overdue())) {
            where.append(" AND NOT ").append(OVERDUE);
        }
        if (c.customerId() != null) {
            where.append(" AND r.customer_id = :customerId");
            params.addValue("customerId", c.customerId());
        }
        if (c.customerIds() != null) {
            where.append(" AND r.customer_id IN (:customerIds)");
            params.addValue("customerIds", c.customerIds());
        }
        if (c.search() != null && !c.search().isBlank()) {
            String like = "%" + c.search().strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            params.addValue("search", like);
            if (c.searchCustomerIds() != null && !c.searchCustomerIds().isEmpty()) {
                where.append(" AND (r.request_number ILIKE :search OR r.customer_id IN (:searchCustomers))");
                params.addValue("searchCustomers", c.searchCustomerIds());
            } else {
                where.append(" AND r.request_number ILIKE :search");
            }
        }
        return where.toString();
    }

    /** The live quote of each of {@code requestIds}: none for a request not quoted, or whose quote was withdrawn unsent. */
    public Map<UUID, LiveQuote> liveQuotes(Collection<UUID> requestIds) {
        Map<UUID, LiveQuote> found = new HashMap<>();
        if (requestIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT q.pricing_request_id, q.id, q.quote_number, q.status, q.version
                  FROM ordering.quote q
                 WHERE q.pricing_request_id IN (:ids) AND NOT (q.status = 'CANCELLED' AND q.sent_at IS NULL)""",
                new MapSqlParameterSource("ids", requestIds), rs -> {
                    UUID request = rs.getObject(1, UUID.class);
                    found.put(request, new LiveQuote(request, rs.getObject(2, UUID.class), rs.getString(3),
                            rs.getString(4), rs.getLong(5)));
                });
        return found;
    }

    /** How many quotes, live or cancelled, were drawn from {@code requestId}: what keys its next draw. */
    public int quoteCount(UUID requestId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE pricing_request_id = :id",
                new MapSqlParameterSource("id", requestId), Integer.class);
        return count == null ? 0 : count;
    }

    /** Every revision of {@code rootId}, oldest first. */
    public List<Revision> revisions(UUID rootId) {
        return jdbc.query("""
                SELECT id, revision_no, status, confirmed_at FROM ordering.pricing_request
                 WHERE root_id = :root ORDER BY revision_no""", new MapSqlParameterSource("root", rootId),
                (rs, n) -> new Revision(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant()));
    }

    /**
     * The earlier requests of {@code customerId} with {@code fingerprint} that were costed, newest cost first: the
     * candidates whose costs a request routed the same way may reuse (D13). Whether one still has its costs in force is
     * the caller's question.
     */
    public List<UUID> reuseCandidates(UUID customerId, String fingerprint, UUID except) {
        return jdbc.query("""
                SELECT id FROM ordering.pricing_request
                 WHERE customer_id = :customer AND fingerprint = :fingerprint AND id <> :except
                   AND costed_at IS NOT NULL
                 ORDER BY costed_at DESC, id DESC
                 LIMIT 20""", new MapSqlParameterSource("customer", customerId).addValue("fingerprint", fingerprint)
                .addValue("except", except), (rs, n) -> rs.getObject(1, UUID.class));
    }

    /**
     * The coordinator's latest route of {@code customerId} (another request than {@code except}) that gives one of
     * {@code skus} a producer: what the routing view fills in, never a suggestion of the system's.
     */
    public java.util.Optional<LastRoute> lastRoute(UUID customerId, Collection<String> skus, UUID except) {
        if (skus.isEmpty()) {
            return java.util.Optional.empty();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                WITH latest AS (
                    SELECT r.id AS request_id, r.request_number, t.id AS route_id, t.warehouse_id
                      FROM ordering.pricing_request r
                      JOIN ordering.pricing_request_route t ON t.id = r.current_route_id
                     WHERE r.customer_id = :customer AND r.id <> :except
                       AND EXISTS (SELECT 1 FROM ordering.pricing_request_line l
                                    WHERE l.pricing_request_id = r.id AND l.sku IN (:skus))
                     ORDER BY t.locked_at DESC, t.id DESC
                     LIMIT 1)
                SELECT latest.request_id, latest.request_number, latest.warehouse_id, l.sku, rl.producer_id
                  FROM latest
                  JOIN ordering.pricing_request_route_line rl ON rl.route_id = latest.route_id
                  JOIN ordering.pricing_request_line l ON l.id = rl.pricing_request_line_id""",
                new MapSqlParameterSource("customer", customerId).addValue("except", except).addValue("skus", skus));
        if (rows.isEmpty()) {
            return java.util.Optional.empty();
        }
        Map<String, UUID> producers = new LinkedHashMap<>();
        rows.forEach(row -> producers.put((String) row.get("sku"), (UUID) row.get("producer_id")));
        Map<String, Object> first = rows.getFirst();
        return java.util.Optional.of(new LastRoute((UUID) first.get("request_id"), (String) first.get("request_number"),
                (UUID) first.get("warehouse_id"), producers));
    }

    /** The newest revision of each design request's pricing request, by design request id: live first, then newest. */
    public Map<UUID, Map<String, Object>> ofQuoteRequests(Collection<UUID> quoteRequestIds) {
        Map<UUID, Map<String, Object>> found = new HashMap<>();
        if (quoteRequestIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT DISTINCT ON (r.source_quote_request_id) r.source_quote_request_id, r.id, r.request_number,
                       r.revision_no, r.status
                  FROM ordering.pricing_request r
                 WHERE r.source_quote_request_id IN (:ids)
                 ORDER BY r.source_quote_request_id,
                          (r.status IN ('CANCELLED', 'SUPERSEDED')), r.revision_no DESC, r.confirmed_at DESC""",
                new MapSqlParameterSource("ids", quoteRequestIds), rs -> {
                    Map<String, Object> row = new HashMap<>();
                    row.put("id", rs.getObject(2, UUID.class));
                    row.put("requestNumber", rs.getString(3));
                    row.put("revisionNo", rs.getInt(4));
                    row.put("status", rs.getString(5));
                    found.put(rs.getObject(1, UUID.class), row);
                });
        return found;
    }

    /** A line of a pricing request still in progress, with its request: a deal at stage PRICING. */
    public record PricingDealLine(UUID projectId, UUID pricingRequestId, String requestNumber, long version,
                                  String status, UUID deliveryAddressId, String deliveryLabel, String sku,
                                  int cartons) {
    }

    /**
     * The lines of every pricing request of {@code projectIds} still in progress and not quoted (THIET-KE L4: a deal
     * at stage PRICING) - waiting for its route or cost, costed, or sent back. A supplement request belongs to its
     * order's deal, and a revision of a request whose quote is in play (a MERGE among them) to that quote's.
     */
    public List<PricingDealLine> pricingDealLines(Collection<UUID> projectIds) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT r.project_id, r.id, r.request_number, r.version, r.status, r.delivery_address_id,
                       nullif(concat_ws(', ', r.delivery_line1, r.delivery_line2, r.delivery_ward_name,
                                        r.delivery_province_name), '') AS address_label,
                       l.sku, l.cartons
                  FROM ordering.pricing_request r
                  JOIN ordering.pricing_request_line l ON l.pricing_request_id = r.id
                 WHERE r.project_id IN (:ids)
                   AND r.status IN ('AWAITING_ROUTE', 'AWAITING_COST', 'COSTED', 'RETURNED')
                   AND r.source <> 'SUPPLEMENT'
                   AND NOT EXISTS (SELECT 1 FROM ordering.quote q
                                     JOIN ordering.pricing_request o ON o.id = q.pricing_request_id
                                    WHERE o.root_id = r.root_id AND q.status <> 'CANCELLED')
                 ORDER BY r.request_number, l.line_no""",
                new MapSqlParameterSource("ids", projectIds), (rs, n) -> new PricingDealLine(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getObject(6, UUID.class), rs.getString(7), rs.getString(8),
                        rs.getInt(9)));
    }

    /** A quote drawn from a design request's pricing request: what the design module reads of it. */
    public record RequestQuote(UUID quoteId, String quoteNumber, java.time.Instant sentAt, String status) {
    }

    /**
     * The quote answering each design request (quote rework 18/12): drawn from a revision of the pricing request Sales
     * confirmed from it, the live one first, else the newest.
     */
    public Map<UUID, RequestQuote> quotesOfQuoteRequests(Collection<UUID> quoteRequestIds) {
        Map<UUID, RequestQuote> found = new HashMap<>();
        if (quoteRequestIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT DISTINCT ON (root.source_quote_request_id) root.source_quote_request_id, q.id, q.quote_number,
                       q.sent_at, q.status
                  FROM ordering.pricing_request root
                  JOIN ordering.pricing_request r ON r.root_id = root.id
                  JOIN ordering.quote q ON q.pricing_request_id = r.id
                 WHERE root.source_quote_request_id IN (:ids) AND root.id = root.root_id
                 ORDER BY root.source_quote_request_id, (q.status = 'CANCELLED' AND q.sent_at IS NULL),
                          q.created_at DESC, q.id DESC""",
                new MapSqlParameterSource("ids", quoteRequestIds), rs -> {
                    java.sql.Timestamp sent = rs.getTimestamp(4);
                    found.put(rs.getObject(1, UUID.class), new RequestQuote(rs.getObject(2, UUID.class),
                            rs.getString(3), sent == null ? null : sent.toInstant(), rs.getString(5)));
                });
        return found;
    }

    /** The open route change (REQUESTED or AWAITING_APPROVAL) of each request, by request id. */
    public Map<UUID, Map<String, Object>> openRouteChanges(Collection<UUID> requestIds) {
        Map<UUID, Map<String, Object>> found = new HashMap<>();
        if (requestIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT pricing_request_id, id, status, requested_at FROM ordering.route_change_request
                 WHERE pricing_request_id IN (:ids) AND status IN ('REQUESTED', 'AWAITING_APPROVAL')""",
                new MapSqlParameterSource("ids", requestIds), rs -> {
                    Map<String, Object> row = new HashMap<>();
                    row.put("id", rs.getObject(2, UUID.class));
                    row.put("status", rs.getString(3));
                    row.put("requestedAt", rs.getTimestamp(4).toInstant());
                    found.put(rs.getObject(1, UUID.class), row);
                });
        return found;
    }

    /**
     * The requests whose step reminder or overdue notice may be due by {@code horizon} (now plus the reminder's lead),
     * earliest due first, at most {@code limit}: the reminder job reads each under its lock and decides by the domain.
     */
    public List<UUID> noticesDue(Instant now, Instant horizon, int limit) {
        return jdbc.query("""
                SELECT id FROM (
                    SELECT id, route_due_at AS due FROM ordering.pricing_request
                     WHERE status = 'AWAITING_ROUTE' AND route_overdue_notified_at IS NULL AND route_due_at <= :horizon
                       AND (route_reminded_at IS NULL OR route_due_at <= :now)
                    UNION ALL
                    SELECT id, cost_due_at FROM ordering.pricing_request
                     WHERE status = 'AWAITING_COST' AND cost_overdue_notified_at IS NULL AND cost_due_at <= :horizon
                       AND (cost_reminded_at IS NULL OR cost_due_at <= :now)
                ) due ORDER BY due, id LIMIT :limit""",
                new MapSqlParameterSource("horizon", java.sql.Timestamp.from(horizon))
                        .addValue("now", java.sql.Timestamp.from(now)).addValue("limit", limit),
                (rs, n) -> rs.getObject(1, UUID.class));
    }

    /** The request a client key confirmed, if any (V20270421001000). */
    public java.util.Optional<UUID> requestOfKey(UUID requestKey) {
        return jdbc.query("SELECT pricing_request_id FROM ordering.pricing_request_key WHERE request_key = :key",
                new MapSqlParameterSource("key", requestKey), (rs, n) -> rs.getObject(1, UUID.class)).stream()
                .findFirst();
    }

    /** Records the client key a request was confirmed with; the request's row is flushed before. */
    public void recordKey(UUID requestKey, UUID pricingRequestId) {
        jdbc.update("INSERT INTO ordering.pricing_request_key (request_key, pricing_request_id) VALUES (:key, :id)",
                new MapSqlParameterSource("key", requestKey).addValue("id", pricingRequestId));
    }

    /** The number of each request of {@code requestIds} (its revision suffix is the caller's). */
    public Map<UUID, String> requestNumbers(Collection<UUID> requestIds) {
        return numbers("SELECT id, request_number FROM ordering.pricing_request WHERE id IN (:ids)", requestIds);
    }

    /** Until when each request's costs are in force: the earliest last day of its sheets in force; none before costed. */
    public Map<UUID, java.time.LocalDate> costValidUntil(Collection<UUID> requestIds) {
        Map<UUID, java.time.LocalDate> found = new HashMap<>();
        if (requestIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT pricing_request_id, min(valid_until) FROM ordering.sku_cost_sheet
                 WHERE pricing_request_id IN (:ids) AND status = 'ACTIVE' GROUP BY pricing_request_id""",
                new MapSqlParameterSource("ids", requestIds),
                rs -> { found.put(rs.getObject(1, UUID.class), rs.getObject(2, java.time.LocalDate.class)); });
        return found;
    }

    /** The number of each quote of {@code quoteIds}. */
    public Map<UUID, String> quoteNumbers(Collection<UUID> quoteIds) {
        return numbers("SELECT id, quote_number FROM ordering.quote WHERE id IN (:ids)", quoteIds);
    }

    /** The number of each order of {@code orderIds}. */
    public Map<UUID, String> orderNumbers(Collection<UUID> orderIds) {
        return numbers("SELECT id, order_number FROM ordering.customer_order WHERE id IN (:ids)", orderIds);
    }

    private Map<UUID, String> numbers(String sql, Collection<UUID> ids) {
        Map<UUID, String> found = new HashMap<>();
        if (ids.isEmpty()) {
            return found;
        }
        jdbc.query(sql, new MapSqlParameterSource("ids", ids),
                rs -> { found.put(rs.getObject(1, UUID.class), rs.getString(2)); });
        return found;
    }
}
