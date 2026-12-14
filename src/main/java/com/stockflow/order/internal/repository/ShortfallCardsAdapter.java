package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.ShortfallCards;
import jakarta.persistence.EntityManager;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Native SQL on {@code ordering.delivery_shortfall_card}, its lines and {@code ordering.order_reduction}, as
 * {@link DeliveryFailureCasesAdapter}: through the {@code EntityManager}, so what the same transaction wrote through JPA
 * (the order's shipments) is flushed before the triggers read it. Every writer holds the order's row lock.
 */
@Repository
class ShortfallCardsAdapter implements ShortfallCards {

    private static final String COLUMNS = """
            c.id, c.code, c.order_id, c.shipment_id, c.delivery_batch_id, c.delivered_on, c.shipment_cartons,
            c.missing_cartons, c.threshold_percent, c.threshold_cartons, c.above_threshold, c.legacy_contract,
            c.choose_due_on, c.status, c.choice, c.choice_source, c.chosen_by, c.chosen_at,
            CAST(c.choice_snapshot AS TEXT), c.target_batch_id, c.reduction_id, c.make_up_shipment_id,
            c.executed_by, c.executed_at, c.on_behalf, c.superseded_by_id, c.closed_at, c.version,
            c.make_up_warehouse_id, c.make_up_travels_with_batch_id, c.make_up_released_at, c.make_up_released_by,
            c.make_up_switched_to_separate, c.make_up_cancelled_at""";

    private final EntityManager entityManager;
    private final AuditorAware<String> auditor;

    ShortfallCardsAdapter(EntityManager entityManager, AuditorAware<String> auditor) {
        this.entityManager = entityManager;
        this.auditor = auditor;
    }

    @Override
    public ShortfallCard save(ShortfallCard c) {
        boolean exists = !entityManager.createNativeQuery(
                        "SELECT 1 FROM ordering.delivery_shortfall_card WHERE id = :id")
                .setParameter("id", c.id()).getResultList().isEmpty();
        if (!exists) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_shortfall_card (id, code, order_id, shipment_id,
                                delivery_batch_id, delivered_on, shipment_cartons, missing_cartons, threshold_percent,
                                threshold_cartons, above_threshold, legacy_contract, choose_due_on, status, choice,
                                choice_source, chosen_at, created_by)
                            VALUES (:id, :code, :order, :shipment, CAST(:batch AS UUID), :deliveredOn, :shipmentCartons,
                                :missing, CAST(:pct AS INTEGER), CAST(:threshold AS INTEGER), :above, :legacy, :due,
                                :status, CAST(:choice AS VARCHAR), CAST(:source AS VARCHAR),
                                CAST(:chosenAt AS TIMESTAMPTZ), CAST(:by AS VARCHAR))""")
                    .setParameter("id", c.id()).setParameter("code", c.code()).setParameter("order", c.orderId())
                    .setParameter("shipment", c.shipmentId()).setParameter("batch", c.deliveryBatchId())
                    .setParameter("deliveredOn", java.sql.Date.valueOf(c.deliveredOn()))
                    .setParameter("shipmentCartons", c.shipmentCartons()).setParameter("missing", c.missingCartons())
                    .setParameter("pct", c.thresholdPercent()).setParameter("threshold", c.thresholdCartons())
                    .setParameter("above", c.aboveThreshold()).setParameter("legacy", c.legacyContract())
                    .setParameter("due", java.sql.Date.valueOf(c.chooseDueOn()))
                    .setParameter("status", c.status().name())
                    .setParameter("choice", c.choice() == null ? null : c.choice().name())
                    .setParameter("source", c.choiceSource() == null ? null : c.choiceSource().name())
                    .setParameter("chosenAt", timestamp(c.chosenAt()))
                    .setParameter("by", auditor.getCurrentAuditor().orElse(null))
                    .executeUpdate();
            for (ShortfallCard.Line line : c.lines()) {
                entityManager.createNativeQuery("""
                                INSERT INTO ordering.delivery_shortfall_card_line (card_id, order_line_id, sku,
                                    shipment_cartons, received_cartons, missing_cartons, reasons)
                                VALUES (:card, :line, :sku, :shipped, :received, :missing,
                                    CAST(string_to_array(:reasons, ',') AS VARCHAR(16)[]))""")
                        .setParameter("card", c.id()).setParameter("line", line.orderLineId())
                        .setParameter("sku", line.sku()).setParameter("shipped", line.shipmentCartons())
                        .setParameter("received", line.receivedCartons()).setParameter("missing", line.missingCartons())
                        .setParameter("reasons", String.join(",", line.reasons()))
                        .executeUpdate();
            }
            return find(c.id()).orElseThrow();
        }
        int updated = entityManager.createNativeQuery("""
                        UPDATE ordering.delivery_shortfall_card
                           SET status = :status, choice = CAST(:choice AS VARCHAR),
                               choice_source = CAST(:source AS VARCHAR), chosen_by = CAST(:chosenBy AS UUID),
                               chosen_at = CAST(:chosenAt AS TIMESTAMPTZ),
                               choice_snapshot = CAST(CAST(:snapshot AS TEXT) AS JSONB),
                               target_batch_id = CAST(:target AS UUID), reduction_id = CAST(:reduction AS UUID),
                               make_up_shipment_id = CAST(:makeUp AS UUID), executed_by = CAST(:executedBy AS UUID),
                               executed_at = CAST(:executedAt AS TIMESTAMPTZ), on_behalf = :onBehalf,
                               superseded_by_id = CAST(:supersededBy AS UUID),
                               closed_at = CAST(:closedAt AS TIMESTAMPTZ),
                               make_up_warehouse_id = CAST(:muWarehouse AS UUID),
                               make_up_travels_with_batch_id = CAST(:muBatch AS UUID),
                               make_up_released_at = CAST(:muReleasedAt AS TIMESTAMPTZ),
                               make_up_released_by = CAST(:muReleasedBy AS UUID),
                               make_up_switched_to_separate = :muSwitched,
                               make_up_cancelled_at = CAST(:muCancelledAt AS TIMESTAMPTZ),
                               last_modified_at = NOW(), last_modified_by = CAST(:by AS VARCHAR),
                               version = version + 1
                         WHERE id = :id AND version = :version""")
                .setParameter("status", c.status().name())
                .setParameter("choice", c.choice() == null ? null : c.choice().name())
                .setParameter("source", c.choiceSource() == null ? null : c.choiceSource().name())
                .setParameter("chosenBy", c.chosenBy()).setParameter("chosenAt", timestamp(c.chosenAt()))
                .setParameter("snapshot", c.choiceSnapshot()).setParameter("target", c.targetBatchId())
                .setParameter("reduction", c.reductionId()).setParameter("makeUp", c.makeUpShipmentId())
                .setParameter("executedBy", c.executedBy()).setParameter("executedAt", timestamp(c.executedAt()))
                .setParameter("onBehalf", c.onBehalf()).setParameter("supersededBy", c.supersededById())
                .setParameter("closedAt", timestamp(c.closedAt()))
                .setParameter("muWarehouse", c.makeUpWarehouseId()).setParameter("muBatch", c.makeUpTravelsWithBatchId())
                .setParameter("muReleasedAt", timestamp(c.makeUpReleasedAt()))
                .setParameter("muReleasedBy", c.makeUpReleasedBy())
                .setParameter("muSwitched", c.makeUpSwitchedToSeparate())
                .setParameter("muCancelledAt", timestamp(c.makeUpCancelledAt()))
                .setParameter("by", auditor.getCurrentAuditor().orElse(null))
                .setParameter("id", c.id()).setParameter("version", c.version())
                .executeUpdate();
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Shortfall card %s changed since it was read"
                    .formatted(c.code()));
        }
        return find(c.id()).orElseThrow();
    }

    @Override
    public Optional<ShortfallCard> find(UUID cardId) {
        return query("WHERE c.id = :value", Map.of("value", cardId), 0).stream().findFirst();
    }

    @Override
    public List<ShortfallCard> ofOrder(UUID orderId) {
        return query("WHERE c.order_id = :value ORDER BY c.created_at, c.id", Map.of("value", orderId), 0);
    }

    @Override
    public Optional<ShortfallCard> liveOfShipment(UUID shipmentId) {
        return query("WHERE c.shipment_id = :value AND c.status IN ('SENT', 'ANSWERED')", Map.of("value", shipmentId),
                0).stream().findFirst();
    }

    @Override
    public List<ShortfallCard> reducedOfShipment(UUID shipmentId) {
        return query("WHERE c.shipment_id = :value AND c.status = 'EXECUTED' AND c.reduction_id IS NOT NULL "
                + "AND EXISTS (SELECT 1 FROM ordering.order_reduction r WHERE r.id = c.reduction_id "
                + "AND r.reverted_at IS NULL)", Map.of("value", shipmentId), 0);
    }

    @Override
    public List<ShortfallCard> list(ShortfallCard.Status status, Collection<UUID> customers, int limit) {
        if (customers != null && customers.isEmpty()) {
            return List.of();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        StringBuilder where = new StringBuilder("WHERE TRUE");
        if (status != null) {
            where.append(" AND c.status = :status");
            parameters.put("status", status.name());
        }
        if (customers != null) {
            where.append(" AND c.order_id IN (SELECT o.id FROM ordering.customer_order o WHERE o.customer_id IN "
                    + "(:customers))");
            parameters.put("customers", List.copyOf(customers));
        }
        // SORT-COL-0303: the card changed last first.
        return query(where + " ORDER BY coalesce(c.last_modified_at, c.created_at) DESC, c.id DESC", parameters,
                limit);
    }

    @Override
    public List<ShortfallCard> sentDueBefore(LocalDate today, int limit) {
        return query("WHERE c.status = 'SENT' AND c.choose_due_on < :today ORDER BY c.choose_due_on, c.id",
                Map.of("today", java.sql.Date.valueOf(today)), limit);
    }

    @Override
    public String nextCode(UUID orderId, String orderNumber) {
        Number taken = (Number) entityManager.createNativeQuery(
                        "SELECT count(*) FROM ordering.delivery_shortfall_card WHERE order_id = :order")
                .setParameter("order", orderId).getSingleResult();
        return orderNumber + "-GT" + (taken.intValue() + 1);
    }

    @Override
    public void saveReduction(Reduction r) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.order_reduction (id, order_id, source, source_id, executed_by, executed_at,
                                                              created_by)
                        VALUES (:id, :order, :source, :sourceId, :by, :at, CAST(:auditor AS VARCHAR))""")
                .setParameter("id", r.id()).setParameter("order", r.orderId()).setParameter("source", r.source())
                .setParameter("sourceId", r.sourceId()).setParameter("by", r.executedBy())
                .setParameter("at", Timestamp.from(r.executedAt()))
                .setParameter("auditor", auditor.getCurrentAuditor().orElse(null))
                .executeUpdate();
        for (ReductionLine line : r.lines()) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.order_reduction_line (reduction_id, order_line_id, delivery_batch_id,
                                                                       cartons, unit_price_gross, amount)
                            VALUES (:reduction, :line, CAST(:batch AS UUID), :cartons, :price, :amount)""")
                    .setParameter("reduction", r.id()).setParameter("line", line.orderLineId())
                    .setParameter("batch", line.deliveryBatchId()).setParameter("cartons", line.cartons())
                    .setParameter("price", line.unitPriceGross()).setParameter("amount", line.amount())
                    .executeUpdate();
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<Reduction> findReduction(UUID reductionId) {
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, order_id, source, source_id, executed_by, executed_at, reverted_at, reverted_by,
                               revert_reason FROM ordering.order_reduction WHERE id = :id""")
                .setParameter("id", reductionId).getResultList();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] r = rows.getFirst();
        List<Object[]> lineRows = entityManager.createNativeQuery("""
                        SELECT order_line_id, delivery_batch_id, cartons, unit_price_gross, amount
                          FROM ordering.order_reduction_line WHERE reduction_id = :id ORDER BY order_line_id""")
                .setParameter("id", reductionId).getResultList();
        List<ReductionLine> lines = lineRows.stream().map(l -> new ReductionLine((UUID) l[0], (UUID) l[1],
                ((Number) l[2]).intValue(), (BigDecimal) l[3], (BigDecimal) l[4])).toList();
        return Optional.of(new Reduction((UUID) r[0], (UUID) r[1], (String) r[2], (UUID) r[3], (UUID) r[4],
                instant(r[5]), instant(r[6]), (UUID) r[7], (String) r[8], lines));
    }

    @Override
    public void revertReduction(UUID reductionId, UUID by, Instant at, String reason) {
        int updated = entityManager.createNativeQuery("""
                        UPDATE ordering.order_reduction SET reverted_at = :at, reverted_by = :by, revert_reason = :reason,
                               last_modified_at = NOW(), version = version + 1
                         WHERE id = :id AND reverted_at IS NULL""")
                .setParameter("at", Timestamp.from(at)).setParameter("by", by).setParameter("reason", reason)
                .setParameter("id", reductionId).executeUpdate();
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Reduction %s was reverted already".formatted(reductionId));
        }
    }

    @Override
    public List<ShortfallCard> makeUpsOf(UUID orderId) {
        return query("WHERE c.order_id = :value AND c.status = 'EXECUTED' "
                + "AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE') ORDER BY c.executed_at, c.id",
                Map.of("value", orderId), 0);
    }

    @Override
    public List<UUID> ordersWantingMakeUpHeld(Collection<String> skus) {
        if (skus != null && skus.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT c.order_id, MIN(c.executed_at) AS first_executed FROM ordering.delivery_shortfall_card c
                 WHERE c.status = 'EXECUTED' AND c.make_up_warehouse_id IS NOT NULL AND c.make_up_released_at IS NULL
                   AND c.make_up_cancelled_at IS NULL""");
        if (skus != null) {
            sql.append("""

                    AND EXISTS (SELECT 1 FROM ordering.delivery_shortfall_card_line l
                                  JOIN ordering.order_line ol ON ol.id = l.order_line_id
                                 WHERE l.card_id = c.id AND ol.sku IN (:skus))""");
        }
        sql.append(" GROUP BY c.order_id ORDER BY first_executed, c.order_id");
        var select = entityManager.createNativeQuery(sql.toString());
        if (skus != null) {
            select.setParameter("skus", List.copyOf(skus));
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = select.getResultList();
        return rows.stream().map(r -> (UUID) r[0]).toList();
    }

    @Override
    public List<Hold> holdsOf(UUID cardId) {
        return holds("h.card_id = :id", cardId);
    }

    @Override
    public List<Hold> makeUpHoldsOfOrder(UUID orderId) {
        return holds("h.card_id IN (SELECT c.id FROM ordering.delivery_shortfall_card c WHERE c.order_id = :id)",
                orderId);
    }

    private List<Hold> holds(String where, UUID id) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT h.card_id, h.order_line_id, h.reservation_id FROM ordering.delivery_shortfall_card_hold h
                         WHERE\s""" + where + " ORDER BY h.created_at, h.reservation_id")
                .setParameter("id", id).getResultList();
        return rows.stream().map(r -> new Hold((UUID) r[0], (UUID) r[1], (UUID) r[2])).toList();
    }

    @Override
    public void recordHolds(UUID cardId, UUID orderLineId, Collection<UUID> reservationIds) {
        for (UUID reservationId : reservationIds) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_shortfall_card_hold (reservation_id, card_id, order_line_id)
                            VALUES (:reservation, :card, :line)
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("reservation", reservationId).setParameter("card", cardId)
                    .setParameter("line", orderLineId).executeUpdate();
        }
    }

    @Override
    public void carry(UUID replaced, Collection<UUID> replacements) {
        for (UUID replacement : replacements) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_shortfall_card_hold (reservation_id, card_id, order_line_id)
                            SELECT :replacement, h.card_id, h.order_line_id
                              FROM ordering.delivery_shortfall_card_hold h WHERE h.reservation_id = :replaced
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("replacement", replacement).setParameter("replaced", replaced).executeUpdate();
        }
    }

    private List<ShortfallCard> query(String where, Map<String, Object> parameters, int limit) {
        var select = entityManager.createNativeQuery("SELECT " + COLUMNS
                + " FROM ordering.delivery_shortfall_card c " + where);
        parameters.forEach(select::setParameter);
        if (limit > 0) {
            select.setMaxResults(limit);
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = select.getResultList();
        if (rows.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = rows.stream().map(r -> (UUID) r[0]).toList();
        @SuppressWarnings("unchecked")
        List<Object[]> lineRows = entityManager.createNativeQuery("""
                        SELECT card_id, order_line_id, sku, shipment_cartons, received_cartons, missing_cartons,
                               array_to_string(reasons, ',')
                          FROM ordering.delivery_shortfall_card_line WHERE card_id IN (:ids)
                         ORDER BY card_id, sku, order_line_id""")
                .setParameter("ids", ids).getResultList();
        Map<UUID, List<ShortfallCard.Line>> lines = new LinkedHashMap<>();
        for (Object[] l : lineRows) {
            String reasons = (String) l[6];
            lines.computeIfAbsent((UUID) l[0], k -> new ArrayList<>()).add(new ShortfallCard.Line((UUID) l[1],
                    (String) l[2], ((Number) l[3]).intValue(), ((Number) l[4]).intValue(), ((Number) l[5]).intValue(),
                    reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(","))));
        }
        return rows.stream().map(r -> new ShortfallCard((UUID) r[0], (String) r[1], (UUID) r[2], (UUID) r[3],
                (UUID) r[4], localDate(r[5]), ((Number) r[6]).intValue(), ((Number) r[7]).intValue(),
                r[8] == null ? null : ((Number) r[8]).intValue(), r[9] == null ? null : ((Number) r[9]).intValue(),
                Boolean.TRUE.equals(r[10]), Boolean.TRUE.equals(r[11]), localDate(r[12]),
                lines.getOrDefault((UUID) r[0], List.of()), ShortfallCard.Status.valueOf((String) r[13]),
                r[14] == null ? null : ShortfallCard.Choice.valueOf((String) r[14]),
                r[15] == null ? null : ShortfallCard.ChoiceSource.valueOf((String) r[15]), (UUID) r[16],
                instant(r[17]), (String) r[18], (UUID) r[19], (UUID) r[20], (UUID) r[21], (UUID) r[22],
                instant(r[23]), Boolean.TRUE.equals(r[24]), (UUID) r[25], instant(r[26]),
                ((Number) r[27]).longValue()).restoreMakeUp((UUID) r[28], (UUID) r[29], instant(r[30]), (UUID) r[31],
                Boolean.TRUE.equals(r[32])).restoreMakeUpCancelled(instant(r[33])))
                .toList();
    }

    private static Timestamp timestamp(Instant at) {
        return at == null ? null : Timestamp.from(at);
    }

    private static LocalDate localDate(Object value) {
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        return value instanceof LocalDate l ? l : null;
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
