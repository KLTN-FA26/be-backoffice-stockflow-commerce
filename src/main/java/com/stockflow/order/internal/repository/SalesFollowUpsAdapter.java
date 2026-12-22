package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.SalesFollowUps;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Native SQL on {@code ordering.sales_contract} and {@code ordering.customer_order}, on the partial indexes
 * {@code ix_sales_contract_sent_unsigned} and {@code ix_customer_order_awaiting_on_signing} (V20261124000200).
 */
@Repository
class SalesFollowUpsAdapter implements SalesFollowUps {

    private final EntityManager entityManager;

    SalesFollowUpsAdapter(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<UnsignedContract> unsignedSince(Instant sentBy, int limit) {
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT c.id, c.contract_number, c.order_id, o.order_number, o.customer_id, c.sent_at
                          FROM ordering.sales_contract c
                          JOIN ordering.customer_order o ON o.id = c.order_id
                         WHERE c.status = 'SENT' AND c.sent_at <= :cutoff
                         ORDER BY c.sent_at DESC, c.id
                         LIMIT :limit""")
                .setParameter("cutoff", sentBy)
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(r -> new UnsignedContract((UUID) r[0], (String) r[1], (UUID) r[2], (String) r[3],
                (UUID) r[4], instant(r[5]))).toList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<UnpaidOrder> unpaidSince(Instant signedBy, int limit) {
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.id, o.order_number, c.id, c.contract_number, o.customer_id, o.contract_signed_at
                          FROM ordering.customer_order o
                          JOIN ordering.sales_contract c ON c.order_id = o.id AND c.status = 'SIGNED'
                         WHERE o.status = 'PENDING_PAYMENT' AND o.contract_signed_at <= :cutoff
                         ORDER BY o.contract_signed_at DESC, o.id
                         LIMIT :limit""")
                .setParameter("cutoff", signedBy)
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(r -> new UnpaidOrder((UUID) r[0], (String) r[1], (UUID) r[2], (String) r[3],
                (UUID) r[4], instant(r[5]))).toList();
    }

    @Override
    public List<WaitingOrder> heldFor(String reason, int limit) {
        return held(reason, "", null, limit);
    }

    @Override
    public List<WaitingOrder> heldAfterVoidedReceipt(int limit) {
        // The note is written by OrderServiceImpl.installmentsShort with the receipt's reference in place of %s.
        return held("PAYMENT", " AND h.note LIKE :note", VOIDED_RECEIPT_HOLD_NOTE.replace("%s", "%"), limit);
    }

    @SuppressWarnings("unchecked")
    private List<WaitingOrder> held(String reason, String holdFilter, String note, int limit) {
        var query = entityManager.createNativeQuery("""
                        SELECT o.id, o.order_number, o.customer_id,
                               COALESCE(h.raised_at, o.contract_signed_at, o.placed_at) AS since
                          FROM ordering.customer_order o
                          LEFT JOIN LATERAL (SELECT h.raised_at, h.note FROM ordering.order_hold h
                                              WHERE h.order_id = o.id AND h.reason = o.hold_reason
                                                AND h.resolved_at IS NULL
                                              ORDER BY h.raised_at DESC
                                              LIMIT 1) h ON TRUE
                         WHERE o.status = 'ON_HOLD' AND o.hold_reason = :reason""" + holdFilter + """

                         ORDER BY since DESC, o.id
                         LIMIT :limit""")
                .setParameter("reason", reason)
                .setParameter("limit", limit);
        if (note != null) {
            query.setParameter("note", note);
        }
        List<Object[]> rows = query.getResultList();
        return rows.stream().map(SalesFollowUpsAdapter::waiting).toList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<WaitingOrder> confirmedWithoutWarehouse(int limit) {
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.id, o.order_number, o.customer_id, o.contract_signed_at
                          FROM ordering.customer_order o
                         WHERE o.status = 'CONFIRMED' AND o.contract_signed_at IS NOT NULL
                           AND o.shipping_warehouse_id IS NULL
                         ORDER BY o.contract_signed_at DESC, o.id
                         LIMIT :limit""")
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(SalesFollowUpsAdapter::waiting).toList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<UUID> awaitingOnSigning(int limit) {
        return entityManager.createNativeQuery("""
                        SELECT o.id
                          FROM ordering.customer_order o
                         WHERE o.status = 'PENDING_PAYMENT' AND o.contract_signed_at IS NOT NULL
                           AND EXISTS (SELECT 1 FROM ordering.sales_contract c
                                        WHERE c.order_id = o.id AND c.status = 'SIGNED')
                         ORDER BY o.contract_signed_at, o.id
                         LIMIT :limit""")
                .setParameter("limit", limit)
                .getResultList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<AwaitingDecision> deliveryFailuresAwaitingDecision(int defaultReplyDays, Instant overdueAt,
                                                                   int limit) {
        // The case view's predicate (DeliveryFailureCasesAdapter.AWAITING_DECISION, review lifecycle m3). The days are
        // the live contract's (uk_sales_contract_order_live: one). Overdue ones the oldest first, so a long list never
        // starves the cases waiting longest; the others the newest first, those just opened.
        // P7a: a GT case counts from its first failure, its own days, and only while OPEN (GT-4, GT-6).
        String days = DeliveryFailureCasesAdapter.replyDays(
                "COALESCE(sc.failed_delivery_reply_days, CAST(:defaultDays AS INTEGER))");
        String overdue = overdueAt == null ? "" : """
                 AND (NOT c.legacy OR c.goods_back_at IS NOT NULL) AND """ + DeliveryFailureCasesAdapter.MAY_BE_OVERDUE
                + """

                 AND CAST(CAST(""" + DeliveryFailureCasesAdapter.REPLY_PERIOD_FROM + """
                               AT TIME ZONE 'Asia/Ho_Chi_Minh' AS DATE)
                          + """ + days + """
                 + 1 AS TIMESTAMP)
                     AT TIME ZONE 'Asia/Ho_Chi_Minh' <= CAST(:overdueAt AS TIMESTAMPTZ)""";
        var query = entityManager.createNativeQuery("""
                        SELECT c.id, c.order_id, o.order_number, o.customer_id, COALESCE(c.receipt_number, '-'),
                               c.opened_at,
                               """ + DeliveryFailureCasesAdapter.REPLY_PERIOD_FROM + " AS reply_period_from," + """
                               CASE WHEN c.last_missed_ride_at > c.goods_back_at THEN c.last_missed_ride_at END,
                               """ + days + """
                                AS reply_days
                          FROM ordering.delivery_failure_case c
                          JOIN ordering.customer_order o ON o.id = c.order_id
                          LEFT JOIN ordering.sales_contract sc ON sc.order_id = c.order_id AND sc.status <> 'CANCELLED'
                         WHERE """ + DeliveryFailureCasesAdapter.AWAITING_DECISION + overdue
                        + (overdueAt == null ? " ORDER BY c.opened_at DESC, c.id" : " ORDER BY reply_period_from, c.id")
                        + " LIMIT :limit")
                .setParameter("defaultDays", defaultReplyDays)
                .setParameter("limit", limit);
        if (overdueAt != null) {
            query.setParameter("overdueAt", java.sql.Timestamp.from(overdueAt));
        }
        List<Object[]> rows = query.getResultList();
        return rows.stream().map(r -> new AwaitingDecision((UUID) r[0], (UUID) r[1], (String) r[2], (UUID) r[3],
                (String) r[4], instant(r[5]), r[6] == null ? null : instant(r[6]), r[7] == null ? null : instant(r[7]),
                ((Number) r[8]).intValue()))
                .toList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<UnansweredQuote> unansweredQuotes(Instant sentBy, Instant now, int limit) {
        // On ix_quote_sent_validity (status = 'SENT'): a handful of rows per salesperson.
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT q.id, q.quote_number, q.customer_id, q.revision, q.sent_at, q.valid_until
                          FROM ordering.quote q
                         WHERE q.status = 'SENT' AND q.sent_at <= :sentBy AND q.valid_until > :now
                         ORDER BY q.sent_at DESC, q.id
                         LIMIT :limit""")
                .setParameter("sentBy", Timestamp.from(sentBy))
                .setParameter("now", Timestamp.from(now))
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(r -> new UnansweredQuote((UUID) r[0], (String) r[1], (UUID) r[2],
                ((Number) r[3]).intValue(), instant(r[4]), instant(r[5]))).toList();
    }

    private static WaitingOrder waiting(Object[] r) {
        return new WaitingOrder((UUID) r[0], (String) r[1], (UUID) r[2], instant(r[3]));
    }

    private static Instant instant(Object value) {
        return switch (value) {
            case Instant instant -> instant;
            case Timestamp timestamp -> timestamp.toInstant();
            case OffsetDateTime offset -> offset.toInstant();
            default -> throw new IllegalStateException("Unexpected timestamp type " + value.getClass());
        };
    }
}
