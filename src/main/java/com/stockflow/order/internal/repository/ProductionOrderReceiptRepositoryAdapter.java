package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ProductionOrderReceiptRepository} over {@code ordering.production_order_receipt}, in SQL: a registration is
 * a handful of columns written twice at most, with no behaviour of its own to map.
 */
@Repository
class ProductionOrderReceiptRepositoryAdapter implements ProductionOrderReceiptRepository {

    private final EntityManager entityManager;
    private final ProductionOrderTouch touch;

    ProductionOrderReceiptRepositoryAdapter(EntityManager entityManager, ProductionOrderTouch touch) {
        this.entityManager = entityManager;
        this.touch = touch;
    }

    @Override
    public Optional<Registered> find(UUID productionOrderId, UUID receiptId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT receipt_number, status FROM ordering.production_order_receipt
                         WHERE production_order_id = :order AND goods_receipt_id = :receipt""")
                .setParameter("order", productionOrderId)
                .setParameter("receipt", receiptId)
                .getResultList();
        return rows.stream().findFirst().map(row -> new Registered(productionOrderId, receiptId, (String) row[0],
                Status.valueOf((String) row[1])));
    }

    @Override
    public void open(UUID productionOrderId, UUID receiptId, String receiptNumber, Instant at) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.production_order_receipt (production_order_id, goods_receipt_id,
                                                                       receipt_number, status, opened_at)
                        VALUES (:order, :receipt, :number, 'DRAFT', :at)""")
                .setParameter("order", productionOrderId)
                .setParameter("receipt", receiptId)
                .setParameter("number", receiptNumber)
                .setParameter("at", at)
                .executeUpdate();
        // A draft receipt against the order is news about it: the warehouse list and this one move together.
        touch.touch(productionOrderId);
    }

    @Override
    public void handOver(UUID receiptId, Map<UUID, Integer> cartonsByLine) {
        cartonsByLine.forEach((lineId, cartons) -> entityManager.createNativeQuery("""
                        INSERT INTO ordering.production_order_receipt_line (goods_receipt_id, production_order_line_id,
                                                                            cartons)
                        VALUES (:receipt, :line, :cartons)""")
                .setParameter("receipt", receiptId)
                .setParameter("line", lineId)
                .setParameter("cartons", cartons)
                .executeUpdate());
    }

    @Override
    public List<OpenHandover> openHandovers(Collection<UUID> productionOrderIds) {
        if (productionOrderIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.production_order_id, r.goods_receipt_id, r.receipt_number, r.opened_at,
                               l.production_order_line_id, l.cartons
                          FROM ordering.production_order_receipt r
                          JOIN ordering.production_order_receipt_line l ON l.goods_receipt_id = r.goods_receipt_id
                         WHERE r.production_order_id IN (:orders) AND r.status = 'DRAFT'
                         ORDER BY r.receipt_number, l.production_order_line_id""")
                .setParameter("orders", productionOrderIds)
                .getResultList();
        Map<UUID, OpenHandover> found = new LinkedHashMap<>();
        rows.forEach(row -> found.computeIfAbsent((UUID) row[1], id -> new OpenHandover((UUID) row[0], id,
                        (String) row[2], (Instant) row[3], new LinkedHashMap<>()))
                .cartonsByLine().put((UUID) row[4], (Integer) row[5]));
        return List.copyOf(found.values());
    }

    @Override
    public Map<UUID, Integer> handedOver(UUID receiptId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT production_order_line_id, cartons FROM ordering.production_order_receipt_line
                         WHERE goods_receipt_id = :receipt ORDER BY production_order_line_id""")
                .setParameter("receipt", receiptId)
                .getResultList();
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        rows.forEach(row -> cartons.put((UUID) row[0], (Integer) row[1]));
        return cartons;
    }

    @Override
    public Map<UUID, Integer> cartonsHandedOver(Collection<UUID> receiptIds) {
        if (receiptIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT goods_receipt_id, SUM(cartons) FROM ordering.production_order_receipt_line
                         WHERE goods_receipt_id IN (:receipts) GROUP BY goods_receipt_id""")
                .setParameter("receipts", receiptIds)
                .getResultList();
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        rows.forEach(row -> cartons.put((UUID) row[0], ((Number) row[1]).intValue()));
        return cartons;
    }

    @Override
    public void settle(UUID productionOrderId, UUID receiptId, Status status, Instant at) {
        if (status == Status.DRAFT) {
            throw new IllegalArgumentException("A registered receipt is settled confirmed or cancelled");
        }
        int settled = entityManager.createNativeQuery("""
                        UPDATE ordering.production_order_receipt SET status = :status, settled_at = :at
                         WHERE production_order_id = :order AND goods_receipt_id = :receipt AND status = 'DRAFT'""")
                .setParameter("status", status.name())
                .setParameter("at", at)
                .setParameter("order", productionOrderId)
                .setParameter("receipt", receiptId)
                .executeUpdate();
        if (settled != 1) {
            // Callers settle only a registered draft; anything else is a fault here, not at commit in a trigger.
            throw new IllegalStateException("Receipt %s of production order %s is not a registered draft"
                    .formatted(receiptId, productionOrderId));
        }
        touch.touch(productionOrderId);
    }

    @Override
    public List<String> drafts(UUID productionOrderId) {
        @SuppressWarnings("unchecked")
        List<String> numbers = entityManager.createNativeQuery("""
                        SELECT receipt_number FROM ordering.production_order_receipt
                         WHERE production_order_id = :order AND status = 'DRAFT' ORDER BY receipt_number""")
                .setParameter("order", productionOrderId)
                .getResultList();
        return numbers;
    }
}
