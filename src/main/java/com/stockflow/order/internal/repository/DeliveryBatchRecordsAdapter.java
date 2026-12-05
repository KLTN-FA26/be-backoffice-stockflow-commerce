package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.WindowChangeReason;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Native SQL on {@code ordering.delivery_batch_hold}, {@code delivery_batch_release} and
 * {@code delivery_batch_window_change}, as {@code SettlementCandidatesAdapter}: plain rows written once, no entity
 * lifecycle to gain from JPA. The tables' triggers check every row against the order's signed contract. A hold's row is
 * deleted only when its carton is removed at the check station ({@link #forget}): the batch lacks it again.
 */
@Repository
class DeliveryBatchRecordsAdapter implements DeliveryBatchRecords {

    private final EntityManager entityManager;

    DeliveryBatchRecordsAdapter(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public List<Hold> holdsOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT reservation_id, delivery_batch_id, order_line_id FROM ordering.delivery_batch_hold
                         WHERE order_id = :order""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(r -> new Hold((UUID) r[0], (UUID) r[1], (UUID) r[2])).toList();
    }

    /**
     * The three reads of many orders bind the order ids as one {@code uuid[]} parameter, never one parameter per id:
     * the driver takes 65,535 at most (review N-4). They join the unnested array rather than ask
     * {@code = ANY(array)}, which would compare each row with every id - with tens of thousands of ids that ran past
     * the statement timeout - where a join is hashed: linear in rows and ids.
     */
    @Override
    public Map<UUID, List<Hold>> holdsOfOrders(Collection<UUID> orderIds) {
        Map<UUID, List<Hold>> byOrder = new HashMap<>();
        if (orderIds.isEmpty()) {
            return byOrder;
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT h.order_id, h.reservation_id, h.delivery_batch_id, h.order_line_id
                          FROM ordering.delivery_batch_hold h
                          JOIN (SELECT DISTINCT unnest(CAST(:orders AS uuid[])) AS id) asked
                            ON asked.id = h.order_id""")
                .setParameter("orders", IdLists.uuidArray(orderIds)).getResultList();
        rows.forEach(r -> byOrder.computeIfAbsent((UUID) r[0], k -> new ArrayList<>())
                .add(new Hold((UUID) r[1], (UUID) r[2], (UUID) r[3])));
        return byOrder;
    }

    @Override
    public void recordHolds(UUID orderId, UUID batchId, UUID orderLineId, Collection<UUID> reservationIds) {
        for (UUID reservationId : reservationIds) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_batch_hold (reservation_id, delivery_batch_id, order_id,
                                                                      order_line_id)
                            VALUES (:reservation, :batch, :order, :line)
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("reservation", reservationId).setParameter("batch", batchId)
                    .setParameter("order", orderId).setParameter("line", orderLineId).executeUpdate();
        }
    }

    @Override
    public void carry(UUID replaced, Collection<UUID> replacements) {
        for (UUID replacement : replacements) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_batch_hold (reservation_id, delivery_batch_id, order_id,
                                                                      order_line_id)
                            SELECT :replacement, h.delivery_batch_id, h.order_id, h.order_line_id
                              FROM ordering.delivery_batch_hold h WHERE h.reservation_id = :replaced
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("replacement", replacement).setParameter("replaced", replaced).executeUpdate();
        }
    }

    @Override
    public boolean forget(UUID orderId, UUID reservationId) {
        return entityManager.createNativeQuery("""
                        DELETE FROM ordering.delivery_batch_hold WHERE reservation_id = :reservation AND order_id = :order""")
                .setParameter("reservation", reservationId).setParameter("order", orderId).executeUpdate() > 0;
    }

    @Override
    public List<Release> releasesOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT delivery_batch_id, seq, warehouse_id, released_at, released_by
                          FROM ordering.delivery_batch_release WHERE order_id = :order ORDER BY seq""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(r -> new Release((UUID) r[0], ((Number) r[1]).intValue(), (UUID) r[2],
                instant(r[3]), (UUID) r[4])).toList();
    }

    @Override
    public Map<UUID, List<Release>> releasesOfOrders(Collection<UUID> orderIds) {
        Map<UUID, List<Release>> byOrder = new HashMap<>();
        if (orderIds.isEmpty()) {
            return byOrder;
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.order_id, r.delivery_batch_id, r.seq, r.warehouse_id, r.released_at, r.released_by
                          FROM ordering.delivery_batch_release r
                          JOIN (SELECT DISTINCT unnest(CAST(:orders AS uuid[])) AS id) asked
                            ON asked.id = r.order_id
                         ORDER BY r.order_id, r.seq""")
                .setParameter("orders", IdLists.uuidArray(orderIds)).getResultList();
        rows.forEach(r -> byOrder.computeIfAbsent((UUID) r[0], k -> new ArrayList<>())
                .add(new Release((UUID) r[1], ((Number) r[2]).intValue(), (UUID) r[3], instant(r[4]), (UUID) r[5])));
        return byOrder;
    }

    @Override
    public List<com.stockflow.order.api.ReleasedBatchOfOrder> lastReleasePerPartiallyFulfilled(UUID warehouseId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.order_id, r.delivery_batch_id
                          FROM ordering.delivery_batch_release r
                          JOIN ordering.customer_order o ON o.id = r.order_id
                         WHERE o.status = 'PARTIALLY_FULFILLED'
                           AND (CAST(:warehouse AS UUID) IS NULL OR o.warehouse_id = CAST(:warehouse AS UUID))
                           AND r.seq = (SELECT max(l.seq) FROM ordering.delivery_batch_release l
                                         WHERE l.order_id = r.order_id)""")
                .setParameter("warehouse", warehouseId).getResultList();
        return rows.stream().map(r -> new com.stockflow.order.api.ReleasedBatchOfOrder((UUID) r[0], (UUID) r[1]))
                .toList();
    }

    @Override
    public void recordRelease(UUID orderId, Release release) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.delivery_batch_release (delivery_batch_id, order_id, seq, warehouse_id,
                                                                     released_at, released_by)
                        VALUES (:batch, :order, :seq, :warehouse, :at, :by)""")
                .setParameter("batch", release.batchId()).setParameter("order", orderId)
                .setParameter("seq", release.seq()).setParameter("warehouse", release.warehouseId())
                .setParameter("at", Timestamp.from(release.releasedAt())).setParameter("by", release.releasedBy())
                .executeUpdate();
    }

    @Override
    public List<ReleasedBatch> releasedBatches(Collection<UUID> warehouseIds, int limit) {
        if (warehouseIds != null && warehouseIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.order_id, r.delivery_batch_id, r.seq, r.warehouse_id, r.released_at,
                               coalesce(o.last_modified_at, o.created_at)
                          FROM ordering.delivery_batch_release r
                          JOIN ordering.customer_order o ON o.id = r.order_id
                         WHERE CAST(:anyWarehouse AS boolean) OR r.warehouse_id IN (:warehouses)
                         ORDER BY coalesce(o.last_modified_at, o.created_at) DESC, r.order_id DESC, r.seq DESC
                         LIMIT :limit""")
                .setParameter("anyWarehouse", warehouseIds == null)
                .setParameter("warehouses", warehouseIds == null ? List.of(new UUID(0, 0)) : List.copyOf(warehouseIds))
                .setParameter("limit", limit).getResultList();
        return rows.stream().map(r -> new ReleasedBatch((UUID) r[0], (UUID) r[1], ((Number) r[2]).intValue(),
                (UUID) r[3], instant(r[4]), instant(r[5]))).toList();
    }

    @Override
    public Map<UUID, Instant> orderChangedAt(Collection<UUID> orderIds) {
        Map<UUID, Instant> byOrder = new HashMap<>();
        if (orderIds.isEmpty()) {
            return byOrder;
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.id, coalesce(o.last_modified_at, o.created_at)
                          FROM ordering.customer_order o
                          JOIN (SELECT DISTINCT unnest(CAST(:orders AS uuid[])) AS id) asked ON asked.id = o.id""")
                .setParameter("orders", IdLists.uuidArray(orderIds)).getResultList();
        rows.forEach(r -> byOrder.put((UUID) r[0], instant(r[1])));
        return byOrder;
    }

    @Override
    public List<WindowChange> windowChangesOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, delivery_batch_id, old_window_start, old_window_end, new_window_start, new_window_end,
                               reason_code, note, evidence_file_key, evidence_file_name, evidence_message_id,
                               changed_by, changed_at
                          FROM ordering.delivery_batch_window_change WHERE order_id = :order
                         ORDER BY changed_at, id""")
                .setParameter("order", orderId).getResultList();
        return rows.stream().map(r -> new WindowChange((UUID) r[0], (UUID) r[1], date(r[2]), date(r[3]), date(r[4]),
                date(r[5]), WindowChangeReason.valueOf((String) r[6]), (String) r[7], (String) r[8], (String) r[9],
                (UUID) r[10], (UUID) r[11], instant(r[12]))).toList();
    }

    @Override
    public Map<UUID, List<WindowChange>> windowChangesOfOrders(Collection<UUID> orderIds) {
        Map<UUID, List<WindowChange>> byOrder = new HashMap<>();
        if (orderIds.isEmpty()) {
            return byOrder;
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT c.order_id, c.id, c.delivery_batch_id, c.old_window_start, c.old_window_end,
                               c.new_window_start, c.new_window_end, c.reason_code, c.note, c.evidence_file_key,
                               c.evidence_file_name, c.evidence_message_id, c.changed_by, c.changed_at
                          FROM ordering.delivery_batch_window_change c
                          JOIN (SELECT DISTINCT unnest(CAST(:orders AS uuid[])) AS id) asked
                            ON asked.id = c.order_id
                         ORDER BY c.order_id, c.changed_at, c.id""")
                .setParameter("orders", IdLists.uuidArray(orderIds)).getResultList();
        rows.forEach(r -> byOrder.computeIfAbsent((UUID) r[0], k -> new ArrayList<>())
                .add(new WindowChange((UUID) r[1], (UUID) r[2], date(r[3]), date(r[4]), date(r[5]), date(r[6]),
                        WindowChangeReason.valueOf((String) r[7]), (String) r[8], (String) r[9], (String) r[10],
                        (UUID) r[11], (UUID) r[12], instant(r[13]))));
        return byOrder;
    }

    @Override
    public void recordWindowChange(UUID orderId, WindowChange change) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.delivery_batch_window_change (id, delivery_batch_id, order_id,
                            old_window_start, old_window_end, new_window_start, new_window_end, reason_code, note,
                            evidence_file_key, evidence_file_name, evidence_message_id, changed_by, changed_at)
                        VALUES (:id, :batch, :order, :oldStart, :oldEnd, :newStart, :newEnd, :reason, :note,
                                CAST(:fileKey AS VARCHAR), CAST(:fileName AS VARCHAR), CAST(:message AS UUID), :by,
                                :at)""")
                .setParameter("id", change.id()).setParameter("batch", change.batchId())
                .setParameter("order", orderId)
                .setParameter("oldStart", Date.valueOf(change.oldStart()))
                .setParameter("oldEnd", Date.valueOf(change.oldEnd()))
                .setParameter("newStart", Date.valueOf(change.newStart()))
                .setParameter("newEnd", Date.valueOf(change.newEnd()))
                .setParameter("reason", change.reason().name()).setParameter("note", change.note())
                .setParameter("fileKey", change.evidenceFileKey()).setParameter("fileName", change.evidenceFileName())
                .setParameter("message", change.evidenceMessageId()).setParameter("by", change.changedBy())
                .setParameter("at", Timestamp.from(change.changedAt()))
                .executeUpdate();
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
