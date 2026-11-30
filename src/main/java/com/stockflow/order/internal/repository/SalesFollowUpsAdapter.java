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
    public List<AwaitingDecision> deliveryFailuresAwaitingDecision(int defaultReplyDays, int limit) {
        // Owed again: the shipment's units left it with no value settled (OrderShipment.owedAgain) - what the order
        // still owes for Sales to decide. The days are the live contract's (uk_sales_contract_order_live: one).
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT c.id, c.order_id, o.order_number, o.customer_id, c.receipt_number, c.opened_at,
                               COALESCE(sc.failed_delivery_reply_days, CAST(:defaultDays AS INTEGER)) AS reply_days
                          FROM ordering.delivery_failure_case c
                          JOIN ordering.customer_order o ON o.id = c.order_id
                          JOIN ordering.order_shipment s ON s.id = c.shipment_id
                          LEFT JOIN ordering.sales_contract sc ON sc.order_id = c.order_id AND sc.status <> 'CANCELLED'
                         WHERE c.status = 'OPEN' AND s.units_closed_at IS NOT NULL AND s.closed_goods_value IS NULL
                         ORDER BY c.opened_at DESC, c.id
                         LIMIT :limit""")
                .setParameter("defaultDays", defaultReplyDays)
                .setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(r -> new AwaitingDecision((UUID) r[0], (UUID) r[1], (String) r[2], (UUID) r[3],
                (String) r[4], instant(r[5]), ((Number) r[6]).intValue())).toList();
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
