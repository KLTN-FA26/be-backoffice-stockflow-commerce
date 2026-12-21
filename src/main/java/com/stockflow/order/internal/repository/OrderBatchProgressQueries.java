package com.stockflow.order.internal.repository;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The order module's own facts behind an order's progress by delivery batch ({@code order :: api OrderBatchProgress}):
 * one statement per kind of fact, each over the whole order, so the count never grows with its batches, production
 * orders, receipts, cases or cards. Read inside schema {@code ordering} only.
 */
@Repository
public class OrderBatchProgressQueries {

    /**
     * The order, the hold it stands on and its live contract (null fields while it has none).
     *
     * @param holdSince         when the hold the order stands on (not one suspended under it) was raised
     * @param creditReviewSince when the pending credit review of the draft was submitted; null when none is pending
     * @param termsReviewSince  when the pending review of its terms was asked; null when none is pending
     */
    public record Head(String orderNumber, UUID customerId, String status, String holdReason, Instant holdSince,
                       UUID shippingWarehouseId, UUID contractId, String contractNumber, String contractStatus,
                       Instant contractSentAt, Instant customerSignedAt, Instant contractSignedAt,
                       Instant creditReviewSince, Instant termsReviewSince) {
    }

    /** A delivery batch of the live contract as the contract wrote it, with the cartons of its lines. */
    public record BatchRow(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, int cartons) {
    }

    /**
     * A production order of the order, not cancelled, not a shortfall's make-up.
     *
     * @param openReceiptAt when the earliest receipt against it still being counted (DRAFT) was opened - goods at the
     *                      dock; null while none is
     * @param lastReceiptAt when the latest receipt against it, not cancelled, was opened
     * @param finishedAt    RECEIVED: when it became so; CLOSED: when it was closed; null otherwise
     */
    public record ProductionRow(UUID batchId, String code, String status, Instant sentAt, LocalDate needByDate,
                                LocalDate expectedCompletionDate, Instant createdAt, int cartons, int receivedCartons,
                                Instant openReceiptAt, Instant lastReceiptAt, Instant finishedAt) {
    }

    /** A failure case or shortfall card still open on a batch, at its stage ({@code OrderBatchProgress.FollowUp}). */
    public record FollowUpRow(UUID batchId, String kind, String stage, Instant since) {
    }

    private final EntityManager entityManager;

    OrderBatchProgressQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /** The order with its hold and its live contract; empty for an unknown order. One statement. */
    public Optional<Head> head(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.order_number, o.customer_id, CAST(o.status AS text), CAST(o.hold_reason AS text),
                               (SELECT max(h.raised_at) FROM ordering.order_hold h
                                 WHERE h.order_id = o.id AND h.resolved_at IS NULL AND h.suspended_at IS NULL),
                               o.shipping_warehouse_id,
                               c.id, c.contract_number, CAST(c.status AS text), c.sent_at, c.customer_signed_at,
                               c.signed_at,
                               CASE WHEN c.credit_review = 'PENDING' THEN
                                    (SELECT max(r.submitted_at) FROM ordering.contract_credit_review r
                                      WHERE r.contract_id = c.id AND r.outcome = 'PENDING') END,
                               CASE WHEN c.terms_review = 'PENDING' THEN c.terms_review_requested_at END
                          FROM ordering.customer_order o
                          LEFT JOIN LATERAL (SELECT k.id, k.contract_number, k.status, k.sent_at, k.customer_signed_at,
                                                    k.signed_at, k.credit_review, k.terms_review,
                                                    k.terms_review_requested_at
                                               FROM ordering.sales_contract k
                                              WHERE k.order_id = o.id AND k.status <> 'CANCELLED'
                                              ORDER BY k.created_at DESC, k.id DESC
                                              LIMIT 1) c ON TRUE
                         WHERE o.id = :order""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().findFirst().map(r -> new Head((String) r[0], (UUID) r[1], (String) r[2], (String) r[3],
                instant(r[4]), (UUID) r[5], (UUID) r[6], (String) r[7], (String) r[8], instant(r[9]), instant(r[10]),
                instant(r[11]), instant(r[12]), instant(r[13])));
    }

    /** The batches of a contract by number, with their cartons. One statement. */
    public List<BatchRow> batches(UUID contractId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT b.id, b.seq, b.window_start, b.window_end,
                               COALESCE((SELECT sum(l.cartons) FROM ordering.delivery_batch_line l
                                          WHERE l.delivery_batch_id = b.id), 0)
                          FROM ordering.delivery_batch b
                         WHERE b.contract_id = :contract
                         ORDER BY b.seq""")
                .setParameter("contract", contractId).getResultList();
        return rows.stream().map(r -> new BatchRow((UUID) r[0], ((Number) r[1]).intValue(), date(r[2]), date(r[3]),
                ((Number) r[4]).intValue())).toList();
    }

    /** Every production order of the order that counts for its batches' progress. One statement. */
    public List<ProductionRow> production(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT p.delivery_batch_id, p.code, CAST(p.status AS text), p.sent_at, p.need_by_date,
                               p.expected_completion_date, p.created_at,
                               COALESCE((SELECT sum(l.cartons) FROM ordering.production_order_line l
                                          WHERE l.production_order_id = p.id), 0),
                               COALESCE((SELECT sum(l.received_cartons) FROM ordering.production_order_line l
                                          WHERE l.production_order_id = p.id), 0),
                               (SELECT min(r.opened_at) FROM ordering.production_order_receipt r
                                 WHERE r.production_order_id = p.id AND r.status = 'DRAFT'),
                               (SELECT max(r.opened_at) FROM ordering.production_order_receipt r
                                 WHERE r.production_order_id = p.id AND r.status <> 'CANCELLED'),
                               CASE p.status
                                    WHEN 'CLOSED' THEN p.closed_at
                                    WHEN 'RECEIVED' THEN (SELECT max(h.changed_at)
                                                            FROM ordering.production_order_status_history h
                                                           WHERE h.production_order_id = p.id
                                                             AND h.to_status = 'RECEIVED')
                               END
                          FROM ordering.production_order p
                         WHERE p.sales_order_id = :order
                           AND p.status <> 'CANCELLED'
                           AND p.kind <> 'MAKE_UP'
                         ORDER BY p.created_at, p.id""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(r -> new ProductionRow((UUID) r[0], (String) r[1], (String) r[2], instant(r[3]),
                date(r[4]), date(r[5]), instant(r[6]), ((Number) r[7]).intValue(), ((Number) r[8]).intValue(),
                instant(r[9]), instant(r[10]), instant(r[11]))).toList();
    }

    /**
     * What is still open after the order's deliveries, by batch: failure cases not closed (17 §4.15) and shortfall cards
     * waiting for Sales, or carried out as a make-up not handed over nor cancelled (17 §4.16). One statement.
     *
     * <p>A failure case: OPEN waits for Sales; AWAITING_CUSTOMER for the customer; REDELIVERY for its goods to come back
     * (the return receipt confirmed), then for its release, then it is RELEASED until the new shipment's result closes
     * it. A card: SENT or ANSWERED waits for Sales to carry it out (GT-43: only Sales do, even an answered one); a
     * make-up carried out waits for its release, then is RELEASED until its shipment is handed over, after which the
     * shipment itself is followed.</p>
     */
    public List<FollowUpRow> followUps(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT f.delivery_batch_id, CAST('FAILURE_CASE' AS text),
                               CAST(CASE WHEN f.status = 'OPEN' THEN 'AWAITING_SALES'
                                         WHEN f.status = 'AWAITING_CUSTOMER' THEN 'AWAITING_CUSTOMER'
                                         WHEN f.released_at IS NOT NULL THEN 'RELEASED'
                                         WHEN f.goods_back_at IS NULL THEN 'AWAITING_GOODS_BACK'
                                         ELSE 'AWAITING_RELEASE' END AS text),
                               CASE WHEN f.status = 'OPEN' THEN f.opened_at
                                    WHEN f.status = 'AWAITING_CUSTOMER' THEN f.decided_at
                                    WHEN f.released_at IS NOT NULL THEN f.released_at
                                    WHEN f.goods_back_at IS NULL THEN f.decided_at
                                    ELSE GREATEST(f.decided_at, f.goods_back_at) END
                          FROM ordering.delivery_failure_case f
                         WHERE f.order_id = :order AND f.status IN ('OPEN', 'AWAITING_CUSTOMER', 'REDELIVERY')
                        UNION ALL
                        SELECT k.delivery_batch_id, CAST('SHORTFALL_CARD' AS text),
                               CAST(CASE WHEN k.status IN ('SENT', 'ANSWERED') THEN 'AWAITING_SALES'
                                         WHEN k.make_up_released_at IS NOT NULL THEN 'RELEASED'
                                         ELSE 'AWAITING_RELEASE' END AS text),
                               CASE WHEN k.status IN ('SENT', 'ANSWERED') THEN k.created_at
                                    WHEN k.make_up_released_at IS NOT NULL THEN k.make_up_released_at
                                    ELSE k.executed_at END
                          FROM ordering.delivery_shortfall_card k
                         WHERE k.order_id = :order
                           AND (k.status IN ('SENT', 'ANSWERED')
                                OR k.status = 'EXECUTED' AND k.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
                                   AND k.make_up_shipment_id IS NULL AND k.make_up_cancelled_at IS NULL)""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(r -> new FollowUpRow((UUID) r[0], (String) r[1], (String) r[2], instant(r[3])))
                .toList();
    }

    private static LocalDate date(Object value) {
        return value instanceof Date d ? d.toLocalDate() : value instanceof LocalDate l ? l : null;
    }

    private static Instant instant(Object value) {
        if (value instanceof Timestamp t) {
            return t.toInstant();
        }
        if (value instanceof OffsetDateTime o) {
            return o.toInstant();
        }
        return value instanceof Instant i ? i : null;
    }
}
