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
 * one statement per kind of fact, each over the whole order, so the count never grows with its batches. Read inside
 * schema {@code ordering} only.
 */
@Repository
public class OrderBatchProgressQueries {

    /** The order, its hold and its live contract (null fields while it has none). */
    public record Head(String orderNumber, UUID customerId, String status, String holdReason, UUID contractId,
                       String contractNumber, String contractStatus, Instant contractSentAt,
                       Instant contractSignedAt) {
    }

    /** A delivery batch of the live contract as the contract wrote it, with the cartons of its lines. */
    public record BatchRow(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, int cartons) {
    }

    /**
     * A production order of the order, not cancelled, not a shortfall's make-up.
     *
     * @param firstReceiptAt   when the first goods receipt against it was opened - the producer's goods at the dock;
     *                         null while none was (a cancelled receipt does not count)
     * @param receivedInFullAt RECEIVED: when it became so; CLOSED: when it was closed; null otherwise
     */
    public record ProductionRow(UUID batchId, String code, String status, Instant sentAt, LocalDate needByDate,
                                LocalDate expectedCompletionDate, Instant createdAt, int cartons, int receivedCartons,
                                Instant firstReceiptAt, Instant receivedInFullAt) {
    }

    private final EntityManager entityManager;

    OrderBatchProgressQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /** The order with its live contract; empty for an unknown order. One statement. */
    public Optional<Head> head(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.order_number, o.customer_id, CAST(o.status AS text), CAST(o.hold_reason AS text),
                               c.id, c.contract_number, CAST(c.status AS text), c.sent_at, c.signed_at
                          FROM ordering.customer_order o
                          LEFT JOIN LATERAL (SELECT k.id, k.contract_number, k.status, k.sent_at, k.signed_at
                                               FROM ordering.sales_contract k
                                              WHERE k.order_id = o.id AND k.status <> 'CANCELLED'
                                              ORDER BY k.created_at DESC, k.id DESC
                                              LIMIT 1) c ON TRUE
                         WHERE o.id = :order""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().findFirst().map(r -> new Head((String) r[0], (UUID) r[1], (String) r[2], (String) r[3],
                (UUID) r[4], (String) r[5], (String) r[6], instant(r[7]), instant(r[8])));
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
                instant(r[9]), instant(r[10]))).toList();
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
