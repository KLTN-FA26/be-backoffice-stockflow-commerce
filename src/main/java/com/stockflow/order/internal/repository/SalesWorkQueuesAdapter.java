package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.SalesWorkQueues;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Native SQL for the Sales work home. Each queue is filtered exactly as the list its home row opens filters it by status
 * (the row's {@code status=...&responsibleToMe=true}), and its waiting-since is the column that records when it started
 * waiting: the customer's answer ({@code responded_at}), the sending, the customer's signature, the request, the case
 * opening, the card. Callers pass a non-empty set of customers.
 */
@Repository
class SalesWorkQueuesAdapter implements SalesWorkQueues {

    private final NamedParameterJdbcTemplate jdbc;

    SalesWorkQueuesAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public SentQuotes unansweredQuotes(Collection<UUID> customerIds, Instant now, Instant firstLine,
                                       Instant secondLine) {
        // On ix_quote_sent_validity (status = 'SENT'), the same predicate as SalesFollowUps.unansweredQuotes.
        return jdbc.queryForObject("""
                        SELECT count(*), min(q.sent_at),
                               count(*) FILTER (WHERE q.sent_at <= :firstLine),
                               count(*) FILTER (WHERE q.sent_at <= :secondLine)
                          FROM ordering.quote q
                         WHERE q.status = 'SENT' AND q.valid_until > :now AND q.customer_id IN (:customers)""",
                new MapSqlParameterSource()
                        .addValue("now", Timestamp.from(now))
                        .addValue("firstLine", Timestamp.from(firstLine))
                        .addValue("secondLine", Timestamp.from(secondLine))
                        .addValue("customers", customerIds),
                (rs, n) -> new SentQuotes(rs.getLong(1), instant(rs.getTimestamp(2)), rs.getLong(3), rs.getLong(4)));
    }

    @Override
    public List<WaitingRequest> waitingPricingRequests(Collection<UUID> customerIds, int limit) {
        return jdbc.query("""
                        SELECT r.id, r.request_number, r.revision_no, r.customer_id, r.status,
                               CASE WHEN r.status = 'AWAITING_ROUTE' THEN r.confirmed_at
                                    ELSE COALESCE(r.feasibility_confirmed_at, r.confirmed_at) END AS since,
                               CASE WHEN r.status = 'AWAITING_ROUTE' THEN r.route_due_at ELSE r.cost_due_at END AS due
                          FROM ordering.pricing_request r
                         WHERE r.status IN ('AWAITING_ROUTE', 'AWAITING_COST') AND r.customer_id IN (:customers)
                         ORDER BY due NULLS LAST, r.id
                         LIMIT :limit""",
                new MapSqlParameterSource().addValue("customers", customerIds).addValue("limit", limit),
                (rs, n) -> new WaitingRequest(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                        rs.getObject(4, UUID.class), rs.getString(5), instant(rs.getTimestamp(6)),
                        instant(rs.getTimestamp(7))));
    }

    @Override
    public long waitingPricingRequestCount(Collection<UUID> customerIds) {
        Long count = jdbc.queryForObject("""
                        SELECT count(*) FROM ordering.pricing_request r
                         WHERE r.status IN ('AWAITING_ROUTE', 'AWAITING_COST') AND r.customer_id IN (:customers)""",
                new MapSqlParameterSource("customers", customerIds), Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public List<Queue> queues(Collection<UUID> customerIds) {
        Map<String, Queue> found = new LinkedHashMap<>();
        jdbc.query("""
                        SELECT 'quote-changes-requested', count(*), min(q.responded_at)
                          FROM ordering.quote q
                         WHERE q.status = 'CHANGES_REQUESTED' AND q.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'quote-accepted', count(*), min(q.responded_at)
                          FROM ordering.quote q
                         WHERE q.status = 'ACCEPTED' AND q.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'contract-awaiting-customer', count(*), min(c.sent_at)
                          FROM ordering.sales_contract c JOIN ordering.customer_order o ON o.id = c.order_id
                         WHERE c.status = 'SENT' AND o.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'contract-awaiting-company', count(*), min(COALESCE(c.customer_signed_at, c.sent_at))
                          FROM ordering.sales_contract c JOIN ordering.customer_order o ON o.id = c.order_id
                         WHERE c.status = 'CUSTOMER_SIGNED' AND o.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'cancellations-pending', count(*), min(r.requested_at)
                          FROM ordering.order_cancellation_request r JOIN ordering.customer_order o ON o.id = r.order_id
                         WHERE r.status = 'PENDING' AND o.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'deliveries-to-decide', count(*), min(f.opened_at)
                          FROM ordering.delivery_failure_case f JOIN ordering.customer_order o ON o.id = f.order_id
                         WHERE f.status = 'OPEN' AND o.customer_id IN (:customers)
                        UNION ALL
                        SELECT 'shortfalls-to-choose', count(*), min(s.created_at)
                          FROM ordering.delivery_shortfall_card s JOIN ordering.customer_order o ON o.id = s.order_id
                         WHERE s.status = 'SENT' AND o.customer_id IN (:customers)""",
                new MapSqlParameterSource("customers", customerIds),
                rs -> {
                    String key = rs.getString(1);
                    found.put(key, new Queue(key, rs.getLong(2), instant(rs.getTimestamp(3))));
                });
        List<Queue> queues = new ArrayList<>();
        for (String key : QUEUE_KEYS) {
            queues.add(found.getOrDefault(key, new Queue(key, 0, null)));
        }
        return queues;
    }

    private static Instant instant(Timestamp at) {
        return at == null ? null : at.toInstant();
    }
}
