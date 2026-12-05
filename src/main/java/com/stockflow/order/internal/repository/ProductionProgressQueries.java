package com.stockflow.order.internal.repository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The reads behind "Tiến độ đơn của khách" ({@code GET /api/v1/production-progress}, role screens G-1): which delivery
 * batches of which orders may show, and, for the batches of one page, their production order, the print sample round
 * waiting for the customer and the open delay alerts. Native SQL inside the {@code ordering} schema only: the customers
 * and warehouses a caller is held to arrive as id sets ({@code = ANY}), never as a join to another schema (ADR-0007).
 *
 * <p>What a batch's state is - waiting for stock, ready, on its way - is not read here: it is worked out from the order's
 * holds and shipments by {@code DeliveryBatchService}, the one place that says it (17 §5.5), and the service asks it.
 * The candidates read here are a superset the service narrows.</p>
 *
 * <p>Every statement reads a fixed number of rows per batch asked about and runs once per call, whatever the page's
 * size. Values are bound; the only text built here is fixed predicates.</p>
 */
@Repository
public class ProductionProgressQueries {

    /**
     * A delivery batch that may show, with what of its order the row shows.
     *
     * @param touchedAt when the row last changed (SORT-COL-0303): the latest of its order's stamp and those of the
     *                  batch's production orders and their sample rounds. A batch has no stamp of its own
     */
    public record Candidate(UUID orderId, String orderNumber, String orderStatus, UUID customerId,
                            UUID shippingWarehouseId, UUID batchId, Instant touchedAt) {
    }

    /**
     * The production order a batch's row shows, with its cartons and what came of them.
     *
     * @param freeSampleRounds the order's live contract's free sample rounds (14 BR-18)
     */
    public record BatchProduction(UUID batchId, UUID productionOrderId, String code, String status,
                                  LocalDate needByDate, LocalDate expectedCompletionDate, int cartons,
                                  int receivedCartons, Integer freeSampleRounds) {
    }

    /** One print sample round of a production order: what counts it and whether it waits for the customer. */
    public record Round(UUID productionOrderId, int roundNo, String reprintReason, String result, Instant openedAt,
                        UUID id, LocalDate physicalSampleSentOn, String customerNote, Instant answeredAt) {
    }

    /** A photo or video of a print sample round, as the sample rounds read lists it (its bytes through view-url). */
    public record Media(UUID roundId, UUID id, String fileName, String contentType, long sizeBytes,
                        Instant uploadedAt) {
    }

    /** An open delay alert of a batch - its own, or one of a production order made for it. */
    public record OpenAlert(UUID batchId, String type, Instant since) {
    }

    /**
     * What the candidates are narrowed by in SQL.
     *
     * @param statuses         the order statuses that may show
     * @param customersIn      only orders of these customers; null for any
     * @param customerId       only this customer's orders; null for any
     * @param salesOrderId     only this order; null for any
     * @param warehousesIn     only orders shipping from these warehouses; null for any
     * @param sampleWaiting    only batches with a production order SAMPLE_PENDING whose latest round waits for the
     *                         customer
     * @param alertTypes       only batches with an open alert of one of these types, on the batch or on a production
     *                         order of it; null for no such narrowing
     */
    public record Narrowing(Collection<String> statuses, Set<UUID> customersIn, UUID customerId, UUID salesOrderId,
                            Set<UUID> warehousesIn, boolean sampleWaiting, Collection<String> alertTypes) {
    }

    private final EntityManager entityManager;

    ProductionProgressQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * The batches of the live (not cancelled) contracts of the orders of a signed contract in {@code statuses} that pass
     * the narrowing, in no particular order. One statement.
     */
    public List<Candidate> candidates(Narrowing narrowing) {
        StringBuilder sql = new StringBuilder("""
                SELECT o.id, o.order_number, o.status, o.customer_id, o.shipping_warehouse_id, b.id AS batch_id,
                       GREATEST(COALESCE(o.last_modified_at, o.created_at),
                                (SELECT max(GREATEST(COALESCE(p.last_modified_at, p.created_at), r.opened_at,
                                                     r.answered_at))
                                   FROM ordering.production_order p
                                   LEFT JOIN ordering.production_order_sample_round r ON r.production_order_id = p.id
                                  WHERE p.delivery_batch_id = b.id)) AS touched_at
                  FROM ordering.customer_order o
                  JOIN ordering.sales_contract c ON c.order_id = o.id AND c.status <> 'CANCELLED'
                  JOIN ordering.delivery_batch b ON b.contract_id = c.id
                 WHERE o.status IN (:statuses)
                   AND o.contract_signed_at IS NOT NULL
                """);
        if (narrowing.customersIn() != null) {
            sql.append("   AND o.customer_id = ANY (CAST(:customersIn AS uuid[]))\n");
        }
        if (narrowing.customerId() != null) {
            sql.append("   AND o.customer_id = :customerId\n");
        }
        if (narrowing.salesOrderId() != null) {
            sql.append("   AND o.id = :salesOrderId\n");
        }
        if (narrowing.warehousesIn() != null) {
            sql.append("   AND o.shipping_warehouse_id = ANY (CAST(:warehousesIn AS uuid[]))\n");
        }
        if (narrowing.sampleWaiting()) {
            // ProductionSampleService.awaiting's rule, by batch: SAMPLE_PENDING, its round not answered.
            sql.append("""
                       AND EXISTS (SELECT 1 FROM ordering.production_order p
                                     JOIN ordering.production_order_sample_round r ON r.production_order_id = p.id
                                    WHERE p.delivery_batch_id = b.id AND p.status = 'SAMPLE_PENDING'
                                      AND r.result IS NULL)
                    """);
        }
        if (narrowing.alertTypes() != null) {
            sql.append("""
                       AND EXISTS (SELECT 1 FROM ordering.delay_alert a
                                    WHERE a.closed_at IS NULL AND a.type IN (:alertTypes)
                                      AND (a.delivery_batch_id = b.id
                                           OR a.production_order_id IN (SELECT p.id FROM ordering.production_order p
                                                                         WHERE p.delivery_batch_id = b.id)))
                    """);
        }
        Query query = entityManager.createNativeQuery(sql.toString()).setParameter("statuses", narrowing.statuses());
        if (narrowing.customersIn() != null) {
            query.setParameter("customersIn", uuidArray(narrowing.customersIn()));
        }
        if (narrowing.customerId() != null) {
            query.setParameter("customerId", narrowing.customerId());
        }
        if (narrowing.salesOrderId() != null) {
            query.setParameter("salesOrderId", narrowing.salesOrderId());
        }
        if (narrowing.warehousesIn() != null) {
            query.setParameter("warehousesIn", uuidArray(narrowing.warehousesIn()));
        }
        if (narrowing.alertTypes() != null) {
            query.setParameter("alertTypes", List.copyOf(narrowing.alertTypes()));
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        return rows.stream().map(r -> new Candidate((UUID) r[0], (String) r[1], (String) r[2], (UUID) r[3],
                (UUID) r[4], (UUID) r[5], instant(r[6]))).toList();
    }

    /**
     * The production order each of {@code batchIds} shows: of those made for the batch and not cancelled, an open one
     * before a finished one, then the newest - a replacement still on its way before the original it makes up. One
     * statement; a batch with none has no entry.
     */
    public List<BatchProduction> productionOf(Collection<UUID> batchIds) {
        if (batchIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT DISTINCT ON (p.delivery_batch_id)
                               p.delivery_batch_id, p.id, p.code, p.status, p.need_by_date, p.expected_completion_date,
                               COALESCE((SELECT sum(l.cartons) FROM ordering.production_order_line l
                                          WHERE l.production_order_id = p.id), 0),
                               COALESCE((SELECT sum(l.received_cartons) FROM ordering.production_order_line l
                                          WHERE l.production_order_id = p.id), 0),
                               (SELECT c.free_sample_rounds FROM ordering.sales_contract c
                                 WHERE c.order_id = p.sales_order_id AND c.status <> 'CANCELLED'
                                 ORDER BY c.created_at DESC LIMIT 1)
                          FROM ordering.production_order p
                         WHERE p.delivery_batch_id = ANY (CAST(:batches AS uuid[]))
                           AND p.status <> 'CANCELLED'
                         ORDER BY p.delivery_batch_id,
                                  CASE WHEN p.status IN ('RECEIVED', 'CLOSED') THEN 1 ELSE 0 END,
                                  p.created_at DESC, p.id""")
                .setParameter("batches", uuidArray(batchIds)).getResultList();
        return rows.stream().map(r -> new BatchProduction((UUID) r[0], (UUID) r[1], (String) r[2], (String) r[3],
                date(r[4]), date(r[5]), ((Number) r[6]).intValue(), ((Number) r[7]).intValue(),
                r[8] == null ? null : ((Number) r[8]).intValue())).toList();
    }

    /** Every print sample round of {@code productionOrderIds}, by production order and round number. One statement. */
    public List<Round> roundsOf(Collection<UUID> productionOrderIds) {
        if (productionOrderIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT production_order_id, round_no, reprint_reason, result, opened_at, id,
                               physical_sample_sent_on, customer_note, answered_at
                          FROM ordering.production_order_sample_round
                         WHERE production_order_id = ANY (CAST(:orders AS uuid[]))
                         ORDER BY production_order_id, round_no""")
                .setParameter("orders", uuidArray(productionOrderIds)).getResultList();
        return rows.stream().map(r -> new Round((UUID) r[0], ((Number) r[1]).intValue(), (String) r[2],
                (String) r[3], instant(r[4]), (UUID) r[5], date(r[6]), (String) r[7], instant(r[8]))).toList();
    }

    /** The photos and videos of {@code roundIds}, oldest first. One statement. */
    public List<Media> mediaOf(Collection<UUID> roundIds) {
        if (roundIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT sample_round_id, id, file_name, content_type, size_bytes, uploaded_at
                          FROM ordering.production_order_sample_media
                         WHERE sample_round_id = ANY (CAST(:rounds AS uuid[]))
                         ORDER BY sample_round_id, uploaded_at, id""")
                .setParameter("rounds", uuidArray(roundIds)).getResultList();
        return rows.stream().map(r -> new Media((UUID) r[0], (UUID) r[1], (String) r[2], (String) r[3],
                ((Number) r[4]).longValue(), instant(r[5]))).toList();
    }

    /**
     * The open alerts of {@code batchIds} of {@code types}: on the batch (PO_NEEDED, DELIVERY_LATE) or on a production
     * order made for it (AT_RISK, PRODUCTION_LATE), oldest first. One statement.
     */
    public List<OpenAlert> openAlertsOf(Collection<UUID> batchIds, Collection<String> types) {
        if (batchIds.isEmpty() || types.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT COALESCE(a.delivery_batch_id, p.delivery_batch_id), a.type, a.opened_at
                          FROM ordering.delay_alert a
                          LEFT JOIN ordering.production_order p ON p.id = a.production_order_id
                         WHERE a.closed_at IS NULL AND a.type IN (:types)
                           AND COALESCE(a.delivery_batch_id, p.delivery_batch_id) = ANY (CAST(:batches AS uuid[]))
                         ORDER BY a.opened_at, a.id""")
                .setParameter("types", List.copyOf(types)).setParameter("batches", uuidArray(batchIds))
                .getResultList();
        return rows.stream().map(r -> new OpenAlert((UUID) r[0], (String) r[1], instant(r[2]))).toList();
    }

    /**
     * Ids as one Postgres array literal, bound as a single parameter and cast in the statement: a reach may name every
     * unowned customer, more ids than one placeholder each would allow. Only UUIDs are written into it.
     */
    private static String uuidArray(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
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
