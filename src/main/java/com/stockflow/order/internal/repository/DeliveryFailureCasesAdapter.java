package com.stockflow.order.internal.repository;

import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.RedeliveryMode;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.AuditorAware;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Native SQL on {@code ordering.delivery_failure_case}, its cartons and its holds, as
 * {@link DeliveryBatchRecordsAdapter}: a case is a handful of columns that move a few times, and its lines are read
 * from the returned shipment ({@code ordering.order_shipment_line}) rather than copied. Through the
 * {@code EntityManager}, not plain JDBC, so that what the same transaction changed through JPA - the shipment made
 * RETURNED, the fee item just opened - is flushed before these statements and their triggers read it.
 *
 * <p>The table's trigger ({@code ordering.check_delivery_failure_case}) checks every write against the shipment, the
 * receipt and the case's own lifecycle.</p>
 */
@Repository
class DeliveryFailureCasesAdapter implements DeliveryFailureCases {

    private static final String COLUMNS = """
            c.id, c.order_id, c.shipment_id, c.delivery_batch_id, c.receipt_id, c.receipt_number, c.warehouse_id,
            c.failure_reason, c.failure_note, c.opened_at, c.status, c.decided_by, c.decided_at, c.decision_note,
            c.failed_trip_fee, c.fee_installment_id, c.carrier_claim, c.released_at, c.released_by,
            c.redelivery_shipment_id, c.redelivered_at, c.closed_at, c.closed_by, c.version, c.decided_cause,
            c.goods_back_at, c.termination_basis, c.redelivery_mode, c.travels_with_batch_id,
            c.redelivery_fee_net, c.redelivery_fee_tax_rate, c.redelivery_fee_tax,
            c.redelivery_fee_cancelled_at, c.redelivery_fee_state,
            c.redelivery_fee_refund_owed, c.redelivery_fee_cancelled_item_id, c.redelivery_withdrawn_reason,
            c.redelivery_withdrawn_at, c.last_missed_ride_at,
            c.legacy, c.fault_group, c.first_failed_on, c.reply_due_on, c.closed_reason, c.failed_shipment_id""";

    /**
     * Review lifecycle m3: the one SQL statement of "a case Sales must decide", as {@code DeliveryFailureService} reads
     * it on a case ({@code awaitingDecision}): OPEN, and its shipment either on its way back (RETURNED, its units still
     * on it) or left owed again and still owed - not ended by a decision (rows of this path), and a line it carried
     * still has a unit in no shipment and not closed ({@code Order.owesUnitsOf}). Alias {@code c} is the case.
     */
    static final String AWAITING_DECISION = """
            ((NOT c.legacy AND c.status IN ('OPEN', 'AWAITING_CUSTOMER'))
             OR (c.legacy AND c.status = 'OPEN' AND EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.id = c.shipment_id AND (
                (s.units_closed_at IS NULL AND s.status = 'RETURNED')
                OR (s.units_closed_at IS NOT NULL AND s.closed_goods_value IS NULL
                    AND (s.path_fixed_at IS NULL OR s.owed_again_ended_at IS NULL)
                    AND EXISTS (SELECT 1 FROM ordering.order_shipment_line sl
                                  JOIN ordering.order_line ol ON ol.id = sl.order_line_id
                                 WHERE sl.shipment_id = s.id
                                   AND ol.quantity - ol.cancelled_quantity > (
                                       SELECT COALESCE(SUM(x.quantity), 0) FROM ordering.order_shipment_line x
                                         JOIN ordering.order_shipment y ON y.id = x.shipment_id
                                        WHERE x.order_line_id = ol.id AND y.units_closed_at IS NULL)))))))""";

    /**
     * Round 5 R5-4, round 6 m6-1: from when the customer's answer period counts, in SQL as
     * {@code DeliveryFailureCase.replyPeriodFrom} - the receipt, or the latest ride the warehouse missed when later
     * ({@code GREATEST} skips a null). Alias {@code c} is the case.
     */
    static final String REPLY_PERIOD_FROM = "(CASE WHEN c.legacy THEN GREATEST(c.goods_back_at, c.last_missed_ride_at)"
            + " ELSE CAST(c.first_failed_on AS TIMESTAMP) AT TIME ZONE 'Asia/Ho_Chi_Minh' END)";

    /**
     * P7a (GT-4): the days of a case's answer period - a GT case's own, fixed at its opening; a legacy case's from its
     * live contract or the default ({@code :defaultReplyDays} / alias {@code sc}).
     */
    static String replyDays(String contractDays) {
        return "(CASE WHEN c.legacy THEN " + contractDays + " ELSE c.reply_due_on - c.first_failed_on END)";
    }

    /** P7a: only an OPEN case is overdue; a GT case waiting for the customer has no deadline (GT-6). */
    static final String MAY_BE_OVERDUE = "(c.legacy OR c.status = 'OPEN')";

    private final EntityManager entityManager;
    private final AuditorAware<String> auditor;

    DeliveryFailureCasesAdapter(EntityManager entityManager, AuditorAware<String> auditor) {
        this.entityManager = entityManager;
        this.auditor = auditor;
    }

    @Override
    public DeliveryFailureCase save(DeliveryFailureCase c) {
        boolean exists = !entityManager.createNativeQuery(
                        "SELECT 1 FROM ordering.delivery_failure_case WHERE id = :id")
                .setParameter("id", c.id()).getResultList().isEmpty();
        if (!exists) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id,
                                receipt_id, receipt_number, warehouse_id, failure_reason, failure_note, status,
                                opened_at, goods_back_at, last_modified_at, last_modified_by, legacy, first_failed_on,
                                reply_due_on, failed_shipment_id)
                            VALUES (:id, :order, :shipment, CAST(:batch AS UUID), CAST(:receipt AS UUID),
                                    CAST(:receiptNumber AS VARCHAR), :warehouse, :reason, CAST(:note AS VARCHAR),
                                    :status, :openedAt, CAST(:goodsBackAt AS TIMESTAMPTZ), NOW(),
                                    CAST(:by AS VARCHAR), :legacy, CAST(:firstFailedOn AS DATE),
                                    CAST(:replyDueOn AS DATE), CAST(:failedShipment AS UUID))""")
                    .setParameter("legacy", c.legacy())
                    .setParameter("firstFailedOn", date(c.firstFailedOn()))
                    .setParameter("replyDueOn", date(c.replyDueOn()))
                    .setParameter("failedShipment", c.legacy() ? null : c.failedShipmentId())
                    .setParameter("id", c.id()).setParameter("order", c.orderId())
                    .setParameter("shipment", c.shipmentId()).setParameter("batch", c.deliveryBatchId())
                    .setParameter("receipt", c.receiptId()).setParameter("receiptNumber", c.receiptNumber())
                    .setParameter("warehouse", c.warehouseId()).setParameter("reason", c.failureReason().name())
                    .setParameter("note", c.failureNote()).setParameter("status", c.status().name())
                    .setParameter("openedAt", Timestamp.from(c.openedAt()))
                    .setParameter("goodsBackAt", timestamp(c.goodsBackAt()))
                    .setParameter("by", auditor.getCurrentAuditor().orElse(null))
                    .executeUpdate();
            for (DeliveryFailureCase.Carton carton : c.cartons()) {
                entityManager.createNativeQuery("""
                                INSERT INTO ordering.delivery_failure_case_carton (case_id, lpn, sku, lot_number,
                                                                                   quantity, condition)
                                VALUES (:id, :lpn, :sku, CAST(:lot AS VARCHAR), :quantity, CAST(:condition AS VARCHAR))""")
                        .setParameter("id", c.id()).setParameter("lpn", carton.lpn()).setParameter("sku", carton.sku())
                        .setParameter("lot", carton.lotNumber()).setParameter("quantity", carton.quantity())
                        .setParameter("condition", carton.condition())
                        .executeUpdate();
            }
            return find(c.id()).orElseThrow();
        }
        // P7a: a GT case's decisions first - the case's trigger looks for the decision it follows.
        saveDecisions(c);
        int updated = entityManager.createNativeQuery("""
                        UPDATE ordering.delivery_failure_case
                           SET status = :status,
                               decided_by = CAST(:decidedBy AS UUID),
                               decided_at = CAST(:decidedAt AS TIMESTAMPTZ),
                               decision_note = CAST(:decisionNote AS VARCHAR),
                               failed_trip_fee = CAST(:fee AS NUMERIC),
                               fee_installment_id = CAST(:feeItem AS UUID),
                               carrier_claim = :carrierClaim,
                               released_at = CAST(:releasedAt AS TIMESTAMPTZ),
                               released_by = CAST(:releasedBy AS UUID),
                               redelivery_shipment_id = CAST(:redelivery AS UUID),
                               redelivered_at = CAST(:redeliveredAt AS TIMESTAMPTZ),
                               closed_at = CAST(:closedAt AS TIMESTAMPTZ),
                               closed_by = CAST(:closedBy AS UUID),
                               decided_cause = CAST(:decidedCause AS VARCHAR),
                               termination_basis = CAST(:basis AS VARCHAR),
                               receipt_id = CAST(:receipt AS UUID),
                               receipt_number = CAST(:receiptNumber AS VARCHAR),
                               warehouse_id = :warehouse,
                               goods_back_at = CAST(:goodsBackAt AS TIMESTAMPTZ),
                               failure_reason = :reason,
                               failure_note = CAST(:note AS VARCHAR),
                               redelivery_mode = CAST(:mode AS VARCHAR),
                               travels_with_batch_id = CAST(:travelsWith AS UUID),
                               redelivery_fee_net = CAST(:feeNet AS NUMERIC),
                               redelivery_fee_tax_rate = CAST(:feeRate AS NUMERIC),
                               redelivery_fee_tax = CAST(:feeTax AS NUMERIC),
                               redelivery_fee_cancelled_at = CAST(:feeCancelledAt AS TIMESTAMPTZ),
                               redelivery_fee_state = CAST(:feeState AS VARCHAR),
                               redelivery_fee_refund_owed = :refundOwed,
                               redelivery_fee_cancelled_item_id = CAST(:cancelledItem AS UUID),
                               redelivery_withdrawn_reason = CAST(:withdrawnReason AS VARCHAR),
                               redelivery_withdrawn_at = CAST(:withdrawnAt AS TIMESTAMPTZ),
                               last_missed_ride_at = CAST(:lastMissedRideAt AS TIMESTAMPTZ),
                               fault_group = CAST(:faultGroup AS VARCHAR),
                               closed_reason = CAST(:closedReason AS VARCHAR),
                               failed_shipment_id = CAST(:failedShipment AS UUID),
                               last_modified_at = NOW(),
                               last_modified_by = CAST(:by AS VARCHAR),
                               version = version + 1
                         WHERE id = :id AND version = :version""")
                .setParameter("mode", c.redelivery() == null ? null : c.redelivery().mode().name())
                .setParameter("travelsWith", c.redelivery() == null ? null : c.redelivery().travelsWithBatchId())
                .setParameter("feeNet", c.redelivery() == null ? null : c.redelivery().feeNet())
                .setParameter("feeRate", c.redelivery() == null ? null : c.redelivery().feeTaxRate())
                .setParameter("feeTax", c.redelivery() == null ? null : c.redelivery().feeTax())
                .setParameter("feeCancelledAt", timestamp(c.redeliveryFeeCancelledAt()))
                .setParameter("feeState", c.feeState() == null ? null : c.feeState().name())
                .setParameter("refundOwed", c.feeRefundOwed())
                .setParameter("cancelledItem", c.cancelledFeeItemId())
                .setParameter("withdrawnReason", c.withdrawnReason() == null ? null : c.withdrawnReason().name())
                .setParameter("withdrawnAt", timestamp(c.withdrawnAt()))
                .setParameter("lastMissedRideAt", timestamp(c.lastMissedRideAt()))
                .setParameter("faultGroup", c.faultGroup() == null ? null : c.faultGroup().name())
                .setParameter("closedReason", c.closedReason() == null ? null : c.closedReason().name())
                .setParameter("failedShipment", c.legacy() ? null : c.failedShipmentId())
                .setParameter("status", c.status().name())
                .setParameter("decidedBy", c.decidedBy()).setParameter("decidedAt", timestamp(c.decidedAt()))
                .setParameter("decisionNote", c.decisionNote()).setParameter("fee", c.failedTripFee())
                .setParameter("feeItem", c.feeInstallmentId()).setParameter("carrierClaim", c.carrierClaim())
                .setParameter("releasedAt", timestamp(c.releasedAt())).setParameter("releasedBy", c.releasedBy())
                .setParameter("redelivery", c.redeliveryShipmentId())
                .setParameter("redeliveredAt", timestamp(c.redeliveredAt()))
                .setParameter("closedAt", timestamp(c.closedAt())).setParameter("closedBy", c.closedBy())
                .setParameter("decidedCause", c.decidedCause() == null ? null : c.decidedCause().name())
                .setParameter("basis", c.terminationBasis() == null ? null : c.terminationBasis().name())
                .setParameter("receipt", c.receiptId()).setParameter("receiptNumber", c.receiptNumber())
                .setParameter("warehouse", c.warehouseId()).setParameter("goodsBackAt", timestamp(c.goodsBackAt()))
                .setParameter("reason", c.failureReason().name()).setParameter("note", c.failureNote())
                .setParameter("by", auditor.getCurrentAuditor().orElse(null))
                .setParameter("id", c.id()).setParameter("version", c.version())
                .executeUpdate();
        if (updated != 1) {
            // Every writer holds the order's row lock, so this is a stale copy written twice, not a race.
            throw new OptimisticLockingFailureException("Delivery failure case %s changed since it was read"
                    .formatted(c.id()));
        }
        return find(c.id()).orElseThrow();
    }

    /**
     * P7a: the decisions of a GT case - each new one inserted, a withdrawal or the shipment that carried it written
     * on the row (the only columns its trigger lets move).
     */
    private void saveDecisions(DeliveryFailureCase c) {
        if (c.legacy() || c.decisions().isEmpty()) {
            return;
        }
        Map<UUID, Object[]> stored = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, withdrawn_at, redelivery_shipment_id, fee_entered_at
                          FROM ordering.delivery_failure_decision
                         WHERE case_id = :case""").setParameter("case", c.id()).getResultList();
        rows.forEach(r -> stored.put((UUID) r[0], r));
        for (com.stockflow.order.internal.domain.DeliveryFailureDecision d : c.decisions()) {
            Object[] row = stored.get(d.id());
            if (row == null) {
                entityManager.createNativeQuery("""
                                INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group,
                                    basis_note, termination_basis, travels_with_batch_id, address_amendment_id,
                                    cancellation_fee, cancellation_fee_bearer, fee_net, fee_tax_rate, fee_tax,
                                    fee_installment_id, decided_by, decided_at, on_behalf, fee_expected,
                                    fee_entered_at, fee_entered_by, created_by)
                                VALUES (:id, :case, :seq, :decision, :fault, :note, CAST(:basis AS VARCHAR),
                                    CAST(:batch AS UUID), CAST(:amendment AS UUID), CAST(:cancelFee AS NUMERIC),
                                    CAST(:bearer AS VARCHAR), :feeNet, CAST(:feeRate AS NUMERIC), :feeTax,
                                    CAST(:feeItem AS UUID), :by, :at, :onBehalf, :feeExpected,
                                    CAST(:enteredAt AS TIMESTAMPTZ), CAST(:enteredBy AS UUID),
                                    CAST(:auditor AS VARCHAR))""")
                        .setParameter("id", d.id()).setParameter("case", c.id()).setParameter("seq", d.seq())
                        .setParameter("decision", d.kind().name()).setParameter("fault", d.faultGroup().name())
                        .setParameter("note", d.basisNote().strip())
                        .setParameter("basis", d.terminationBasis() == null ? null : d.terminationBasis().name())
                        .setParameter("batch", d.travelsWithBatchId())
                        .setParameter("amendment", d.addressAmendmentId())
                        .setParameter("cancelFee", d.cancellationFee())
                        .setParameter("bearer", d.cancellationFeeBearer())
                        .setParameter("feeNet", d.feeNet()).setParameter("feeRate", d.feeTaxRate())
                        .setParameter("feeTax", d.feeTax()).setParameter("feeItem", d.feeInstallmentId())
                        .setParameter("by", d.decidedBy()).setParameter("at", Timestamp.from(d.decidedAt()))
                        .setParameter("onBehalf", d.onBehalf())
                        .setParameter("feeExpected", d.feeExpected())
                        .setParameter("enteredAt", timestamp(d.feeEnteredAt()))
                        .setParameter("enteredBy", d.feeEnteredBy())
                        .setParameter("auditor", auditor.getCurrentAuditor().orElse(null))
                        .executeUpdate();
            } else if ((row[1] == null && d.withdrawnAt() != null)
                    || (row[2] == null && d.redeliveryShipmentId() != null)
                    || (row[3] == null && d.feeEnteredAt() != null)) {
                // The fee columns move once, from not entered to entered (tg_delivery_failure_decision); written as
                // they stand otherwise, which the trigger takes as unchanged.
                entityManager.createNativeQuery("""
                                UPDATE ordering.delivery_failure_decision
                                   SET fee_net = :feeNet, fee_tax_rate = CAST(:feeRate AS NUMERIC), fee_tax = :feeTax,
                                       fee_installment_id = CAST(:feeItem AS UUID),
                                       fee_entered_at = CAST(:enteredAt AS TIMESTAMPTZ),
                                       fee_entered_by = CAST(:enteredBy AS UUID),
                                       withdrawn_at = CAST(:withdrawnAt AS TIMESTAMPTZ),
                                       withdrawn_by = CAST(:withdrawnBy AS UUID),
                                       withdrawn_reason = CAST(:reason AS VARCHAR),
                                       redelivery_shipment_id = CAST(:shipment AS UUID),
                                       last_modified_at = NOW(), last_modified_by = CAST(:auditor AS VARCHAR),
                                       version = version + 1
                                 WHERE id = :id""")
                        .setParameter("withdrawnAt", timestamp(d.withdrawnAt()))
                        .setParameter("withdrawnBy", d.withdrawnBy()).setParameter("reason", d.withdrawnReason())
                        .setParameter("shipment", d.redeliveryShipmentId())
                        .setParameter("feeNet", d.feeNet()).setParameter("feeRate", d.feeTaxRate())
                        .setParameter("feeTax", d.feeTax()).setParameter("feeItem", d.feeInstallmentId())
                        .setParameter("enteredAt", timestamp(d.feeEnteredAt()))
                        .setParameter("enteredBy", d.feeEnteredBy())
                        .setParameter("auditor", auditor.getCurrentAuditor().orElse(null))
                        .setParameter("id", d.id()).executeUpdate();
            }
        }
    }

    /** The decisions of the GT cases among {@code ids}, oldest first. */
    private Map<UUID, List<com.stockflow.order.internal.domain.DeliveryFailureDecision>> decisionsOf(List<UUID> ids) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT case_id, id, seq, decision, fault_group, basis_note, termination_basis,
                               travels_with_batch_id, address_amendment_id, cancellation_fee, cancellation_fee_bearer,
                               fee_net, fee_tax_rate, fee_tax, fee_installment_id, redelivery_shipment_id, decided_by,
                               decided_at, on_behalf, withdrawn_at, withdrawn_by, withdrawn_reason, fee_expected,
                               fee_entered_at, fee_entered_by
                          FROM ordering.delivery_failure_decision WHERE case_id IN (:ids) ORDER BY case_id, seq""")
                .setParameter("ids", ids).getResultList();
        Map<UUID, List<com.stockflow.order.internal.domain.DeliveryFailureDecision>> decisions = new LinkedHashMap<>();
        for (Object[] r : rows) {
            decisions.computeIfAbsent((UUID) r[0], k -> new ArrayList<>()).add(
                    new com.stockflow.order.internal.domain.DeliveryFailureDecision((UUID) r[1],
                            ((Number) r[2]).intValue(),
                            com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind.valueOf((String) r[3]),
                            com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.valueOf(
                                    (String) r[4]), (String) r[5],
                            r[6] == null ? null : DeliveryFailureCase.TerminationBasis.valueOf((String) r[6]),
                            (UUID) r[7], (UUID) r[8], (BigDecimal) r[9], (String) r[10], (BigDecimal) r[11],
                            (BigDecimal) r[12], (BigDecimal) r[13], (UUID) r[14], (UUID) r[15], (UUID) r[16],
                            instant(r[17]), Boolean.TRUE.equals(r[18]), instant(r[19]), (UUID) r[20],
                            (String) r[21], Boolean.TRUE.equals(r[22]), instant(r[23]), (UUID) r[24]));
        }
        return decisions;
    }

    @Override
    public void releasedStraightToCheck(UUID caseId) {
        // A column the entity does not map: written here only, so a later save of the case leaves it as it is.
        entityManager.flush();
        entityManager.createNativeQuery("UPDATE ordering.delivery_failure_case SET straight_to_check = TRUE "
                + "WHERE id = :id").setParameter("id", caseId).executeUpdate();
    }

    @Override
    @SuppressWarnings("unchecked")
    public java.util.Set<UUID> straightToCheck(Collection<UUID> caseIds) {
        if (caseIds.isEmpty()) {
            return java.util.Set.of();
        }
        List<UUID> found = entityManager.createNativeQuery("SELECT id FROM ordering.delivery_failure_case "
                + "WHERE id IN (:ids) AND straight_to_check", UUID.class).setParameter("ids", caseIds).getResultList();
        return java.util.Set.copyOf(found);
    }

    @Override
    public int appendCartons(UUID caseId, List<DeliveryFailureCase.Carton> cartons) {
        int added = 0;
        for (DeliveryFailureCase.Carton carton : cartons) {
            added += entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_failure_case_carton (case_id, lpn, sku, lot_number, quantity,
                                                                               condition)
                            VALUES (:id, :lpn, :sku, CAST(:lot AS VARCHAR), :quantity, CAST(:condition AS VARCHAR))
                            ON CONFLICT (case_id, lpn) DO NOTHING""")
                    .setParameter("id", caseId).setParameter("lpn", carton.lpn()).setParameter("sku", carton.sku())
                    .setParameter("lot", carton.lotNumber()).setParameter("quantity", carton.quantity())
                    .setParameter("condition", carton.condition())
                    .executeUpdate();
        }
        if (added > 0) {
            // A later receipt of the same shipment brings cartons to a case without writing its row (WF-05, owner
            // decision SORT-COL-0303: the list is the case changed last first). The database clock at this statement:
            // NOW() is the start of the transaction, and would tie with the stamp of a save made a moment before in it.
            // Only a case that can still change: ordering.check_delivery_failure_case refuses any update of a
            // REDELIVERED or CANCELLED one ("it is CANCELLED and does not change"), which would roll the receipt back
            // (a termination before the receipt, FtlDispatchIntegrationTest.aTerminationBeforeTheReceipt).
            entityManager.createNativeQuery("UPDATE ordering.delivery_failure_case SET "
                            + "last_modified_at = clock_timestamp() WHERE id = :id "
                            + "AND status IN ('OPEN', 'REDELIVERY', 'AWAITING_CUSTOMER')")
                    .setParameter("id", caseId).executeUpdate();
        }
        return added;
    }

    @Override
    public Optional<DeliveryFailureCase> find(UUID id) {
        return queryBy("WHERE c.id = :value ORDER BY c.opened_at, c.id", id, 0).stream().findFirst();
    }

    @Override
    public Optional<DeliveryFailureCase> findByShipment(UUID shipmentId) {
        // P7a (GT-30): a GT case answers the failure of the redelivery that failed again too.
        return queryBy("WHERE c.shipment_id = :value OR c.failed_shipment_id = :value ORDER BY c.opened_at, c.id",
                shipmentId, 0).stream().findFirst();
    }

    @Override
    public List<DeliveryFailureCase> findByRedeliveryShipment(UUID shipmentId) {
        return queryBy("WHERE c.redelivery_shipment_id = :value ORDER BY c.opened_at, c.id", shipmentId, 0);
    }

    @Override
    public List<DeliveryFailureCase> ofOrder(UUID orderId) {
        return queryBy("WHERE c.order_id = :value ORDER BY c.opened_at, c.id", orderId, 0);
    }

    @Override
    public List<DeliveryFailureCase> list(DeliveryFailureCase.Status status, Collection<UUID> warehouses,
                                          Collection<UUID> customers, Overdue overdue, int limit) {
        if (keepsNone(warehouses, customers)) {
            return List.of();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        String where = where(status, warehouses, customers, overdue, parameters);
        return query(where + " ORDER BY coalesce(c.last_modified_at, c.created_at) DESC, c.id DESC", parameters, limit);
    }

    @Override
    public List<DeliveryFailureCase> withRefundOwed(Collection<UUID> warehouses, Collection<UUID> customers,
                                                    int limit) {
        if (keepsNone(warehouses, customers)) {
            return List.of();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        StringBuilder where = new StringBuilder("WHERE c.redelivery_fee_refund_owed > 0");
        if (warehouses != null) {
            where.append(" AND c.warehouse_id IN (:warehouses)");
            parameters.put("warehouses", warehouses);
        }
        if (customers != null) {
            where.append(" AND c.order_id IN (SELECT o.id FROM ordering.customer_order o WHERE o.customer_id IN "
                    + "(:customers))");
            parameters.put("customers", customers);
        }
        return query(where + " ORDER BY c.redelivered_at DESC, c.id DESC", parameters, limit);
    }

    @Override
    public List<DeliveryFailureCase> withFeePending(Collection<UUID> warehouses, int limit) {
        if (warehouses != null && warehouses.isEmpty()) {
            return List.of();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        // ix_delivery_failure_decision_fee_pending: the partial index of exactly these decisions. A case may hold two
        // (one carried out and failed again, then the next, GT-30): EXISTS keeps it once.
        String pending = "FROM ordering.delivery_failure_decision d WHERE d.case_id = c.id AND d.fee_expected"
                + " AND d.fee_entered_at IS NULL AND d.withdrawn_at IS NULL";
        // Decision of 19/12/2026: a cancelled order takes no fee, so its decisions leave the list.
        StringBuilder where = new StringBuilder("WHERE NOT c.legacy AND EXISTS (SELECT 1 " + pending + ")"
                + " AND NOT EXISTS (SELECT 1 FROM ordering.customer_order o WHERE o.id = c.order_id"
                + " AND o.status = 'CANCELLED')");
        if (warehouses != null) {
            where.append(" AND c.warehouse_id IN (:warehouses)");
            parameters.put("warehouses", warehouses);
        }
        return query(where + " ORDER BY (SELECT min(d.decided_at) " + pending + "), c.id", parameters, limit);
    }

    @Override
    public void recordFeeRefund(FeeRefund refund) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.delivery_failure_fee_refund (id, case_id, amount, refunded_on, reference,
                                                                          note, recorded_by, recorded_at)
                        VALUES (:id, :case, :amount, :on, :reference, CAST(:note AS VARCHAR), :by, :at)""")
                .setParameter("id", refund.id()).setParameter("case", refund.caseId())
                .setParameter("amount", refund.amount()).setParameter("on", java.sql.Date.valueOf(refund.refundedOn()))
                .setParameter("reference", refund.reference()).setParameter("note", refund.note())
                .setParameter("by", refund.recordedBy()).setParameter("at", Timestamp.from(refund.recordedAt()))
                .executeUpdate();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<FeeRefund> feeRefundsOf(UUID caseId) {
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.id, r.case_id, r.amount, r.refunded_on, r.reference, r.note, r.recorded_by, r.recorded_at,
                               v.voided_at, v.voided_by, v.reason
                          FROM ordering.delivery_failure_fee_refund r
                          LEFT JOIN ordering.delivery_failure_fee_refund_void v ON v.refund_id = r.id
                         WHERE r.case_id = :case ORDER BY r.recorded_at, r.id""")
                .setParameter("case", caseId).getResultList();
        return rows.stream().map(r -> new FeeRefund((UUID) r[0], (UUID) r[1], (BigDecimal) r[2],
                ((java.sql.Date) r[3]).toLocalDate(), (String) r[4], (String) r[5], (UUID) r[6], instant(r[7]),
                instant(r[8]), (UUID) r[9], (String) r[10])).toList();
    }

    @Override
    public void voidFeeRefund(UUID refundId, String reason, UUID by, Instant at) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.delivery_failure_fee_refund_void (refund_id, reason, voided_by, voided_at)
                        VALUES (:refund, :reason, :by, :at)""")
                .setParameter("refund", refundId).setParameter("reason", reason).setParameter("by", by)
                .setParameter("at", Timestamp.from(at)).executeUpdate();
    }

    @Override
    public long count(DeliveryFailureCase.Status status, Collection<UUID> warehouses, Collection<UUID> customers,
                      Overdue overdue) {
        if (keepsNone(warehouses, customers)) {
            return 0;
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        var select = entityManager.createNativeQuery("SELECT count(*) FROM ordering.delivery_failure_case c "
                + where(status, warehouses, customers, overdue, parameters));
        parameters.forEach(select::setParameter);
        return ((Number) select.getSingleResult()).longValue();
    }

    /**
     * Warehouses given and empty keep no case: nothing is read, and never every case. Customers given and empty are
     * refused: the service answers that caller without a read.
     */
    private static boolean keepsNone(Collection<UUID> warehouses, Collection<UUID> customers) {
        if (customers != null && customers.isEmpty()) {
            throw new IllegalArgumentException(
                    "No customer to list: a caller who answers for none is answered without a read");
        }
        return warehouses != null && warehouses.isEmpty();
    }

    /**
     * The list's and the count's one filter, so the tile's count is the length of the list it opens. The customer is
     * the order's, read by a subquery in this schema.
     */
    private static String where(DeliveryFailureCase.Status status, Collection<UUID> warehouses,
                                Collection<UUID> customers, Overdue overdue, Map<String, Object> parameters) {
        StringBuilder where = new StringBuilder("WHERE TRUE");
        if (overdue != null) {
            // R3, as FailedDeliveryReplyDays and the case's view count it: awaiting a decision, the goods back, and the
            // start of the day after the last day to answer reached - counted from the receipt, the days from the
            // order's live contract, or the default for a contract without the clause.
            where.append(" AND ").append(AWAITING_DECISION).append(" AND ").append(MAY_BE_OVERDUE)
                    .append(" AND (NOT c.legacy OR c.goods_back_at IS NOT NULL)")
                    .append(" AND (CAST(CAST(").append(REPLY_PERIOD_FROM)
                    .append(" AT TIME ZONE 'Asia/Ho_Chi_Minh' AS DATE)")
                    .append(" + ").append(replyDays("COALESCE((SELECT sc.failed_delivery_reply_days FROM "
                            + "ordering.sales_contract sc WHERE sc.order_id = c.order_id AND sc.status <> 'CANCELLED' "
                            + "LIMIT 1), CAST(:defaultReplyDays AS INTEGER))"))
                    .append(" + 1 AS TIMESTAMP)")
                    .append(" AT TIME ZONE 'Asia/Ho_Chi_Minh') <= CAST(:overdueAt AS TIMESTAMPTZ)");
            parameters.put("defaultReplyDays", overdue.defaultReplyDays());
            parameters.put("overdueAt", Timestamp.from(overdue.now()));
        }
        if (status != null) {
            where.append(" AND c.status = :status");
            parameters.put("status", status.name());
        }
        if (warehouses != null) {
            where.append(" AND c.warehouse_id IN (:warehouses)");
            parameters.put("warehouses", List.copyOf(warehouses));
        }
        if (customers != null) {
            where.append(" AND c.order_id IN (SELECT o.id FROM ordering.customer_order o"
                    + " WHERE o.customer_id IN (:customers))");
            parameters.put("customers", List.copyOf(customers));
        }
        return where.toString();
    }

    @Override
    public List<UUID> ordersWantingGoodsHeld(Collection<String> skus) {
        if (skus != null && skus.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT c.order_id, MIN(c.opened_at) AS first_opened FROM ordering.delivery_failure_case c
                 WHERE (c.status IN ('OPEN', 'AWAITING_CUSTOMER')
                        OR (c.status = 'REDELIVERY' AND c.released_at IS NULL))""");
        if (skus != null) {
            // Review stock m5: the SKUs of the order lines its shipment carried - not of the cartons that came back,
            // which may be missing - are the goods it waits for.
            sql.append("""

                    AND EXISTS (SELECT 1 FROM ordering.order_shipment_line sl
                                  JOIN ordering.order_line ol ON ol.id = sl.order_line_id
                                 WHERE sl.shipment_id = c.shipment_id AND ol.sku IN (:skus))""");
        }
        sql.append(" GROUP BY c.order_id ORDER BY first_opened, c.order_id");
        var select = entityManager.createNativeQuery(sql.toString());
        if (skus != null) {
            select.setParameter("skus", List.copyOf(skus));
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = select.getResultList();
        return rows.stream().map(r -> (UUID) r[0]).toList();
    }

    @Override
    public List<com.stockflow.order.api.ReleasedRedeliveryOfOrder> releasedRedeliveriesOfPartiallyFulfilled(
            UUID warehouseId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT x.order_id, x.id, x.released_at, x.make_up FROM (
                            SELECT c.order_id, c.id, c.released_at, FALSE AS make_up
                              FROM ordering.delivery_failure_case c
                              JOIN ordering.customer_order o ON o.id = c.order_id
                             WHERE c.status = 'REDELIVERY' AND c.released_at IS NOT NULL
                               AND o.status = 'PARTIALLY_FULFILLED'
                               AND (CAST(:warehouse AS UUID) IS NULL OR c.warehouse_id = CAST(:warehouse AS UUID))
                            -- P7c: a make-up delivery released and not handed over is picked the same way.
                            UNION ALL
                            SELECT k.order_id, k.id, k.make_up_released_at, TRUE
                              FROM ordering.delivery_shortfall_card k
                              JOIN ordering.customer_order o ON o.id = k.order_id
                             WHERE k.make_up_released_at IS NOT NULL AND k.make_up_shipment_id IS NULL
                               AND k.make_up_cancelled_at IS NULL
                               AND o.status = 'PARTIALLY_FULFILLED'
                               AND (CAST(:warehouse AS UUID) IS NULL
                                    OR k.make_up_warehouse_id = CAST(:warehouse AS UUID))) x
                         ORDER BY x.released_at, x.id""")
                .setParameter("warehouse", warehouseId).getResultList();
        // GT-30: a failure case's release time tells a pick of this trip from one of an earlier trip; a make-up's none.
        return rows.stream().map(r -> new com.stockflow.order.api.ReleasedRedeliveryOfOrder((UUID) r[0], (UUID) r[1],
                Boolean.TRUE.equals(r[3]) ? null : instant(r[2]))).toList();
    }

    @Override
    public Map<UUID, ShipmentCase> casesOfShipments(
            Collection<UUID> shipmentIds) {
        List<UUID> wanted = shipmentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT c.shipment_id, c.id, c.status FROM ordering.delivery_failure_case c
                         WHERE c.shipment_id IN (:shipments)""")
                .setParameter("shipments", wanted).getResultList();
        Map<UUID, ShipmentCase> cases = new LinkedHashMap<>();
        for (Object[] row : rows) {
            cases.put((UUID) row[0], new ShipmentCase((UUID) row[1],
                    DeliveryFailureCase.Status.valueOf((String) row[2])));
        }
        return cases;
    }

    @Override
    public List<UUID> ordersReturnedByCancellation(int skip, int limit) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.id, MIN(r.outcome_at) AS first_returned
                          FROM ordering.customer_order o
                          -- WF-05 Q-12: a shipment closed as lost ended undelivered too (units_closed_at).
                          JOIN ordering.order_shipment r ON r.order_id = o.id
                                                        AND (r.status = 'RETURNED' OR r.units_closed_at IS NOT NULL)
                         WHERE (o.status = 'RETURNED'
                                AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                                                 WHERE s.order_id = o.id AND s.status = 'DELIVERED'))
                            OR (o.status = 'PARTIALLY_FULFILLED'
                                AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.order_id = o.id
                                                   AND s.status NOT IN ('DELIVERED', 'RETURNED')
                                                   AND s.units_closed_at IS NULL))
                         GROUP BY o.id ORDER BY first_returned, o.id""")
                .setFirstResult(skip).setMaxResults(limit).getResultList();
        return rows.stream().map(r -> (UUID) r[0]).toList();
    }

    @Override
    public boolean hasUndecided(UUID orderId) {
        return !entityManager.createNativeQuery("""
                        SELECT 1 FROM ordering.delivery_failure_case
                         WHERE order_id = :order AND status IN ('OPEN', 'REDELIVERY', 'AWAITING_CUSTOMER')
                         LIMIT 1""")
                .setParameter("order", orderId).getResultList().isEmpty();
    }

    @Override
    public List<Hold> holdsOf(UUID caseId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT reservation_id, case_id, order_line_id FROM ordering.delivery_failure_case_hold
                         WHERE case_id = :id ORDER BY created_at, reservation_id""")
                .setParameter("id", caseId).getResultList();
        return rows.stream().map(r -> new Hold((UUID) r[0], (UUID) r[1], (UUID) r[2])).toList();
    }

    @Override
    public void recordHolds(UUID caseId, UUID orderLineId, Collection<UUID> reservationIds) {
        for (UUID reservationId : reservationIds) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_failure_case_hold (reservation_id, case_id, order_line_id)
                            VALUES (:reservation, :id, :line)
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("reservation", reservationId).setParameter("id", caseId)
                    .setParameter("line", orderLineId).executeUpdate();
        }
    }

    @Override
    public void carry(UUID replaced, Collection<UUID> replacements) {
        for (UUID replacement : replacements) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.delivery_failure_case_hold (reservation_id, case_id, order_line_id)
                            SELECT :replacement, h.case_id, h.order_line_id
                              FROM ordering.delivery_failure_case_hold h WHERE h.reservation_id = :replaced
                            ON CONFLICT (reservation_id) DO NOTHING""")
                    .setParameter("replacement", replacement).setParameter("replaced", replaced).executeUpdate();
        }
    }

    /** The cases {@code where} keeps, each with its shipment's lines and its cartons: three statements, not 2n + 1. */
    private List<DeliveryFailureCase> queryBy(String where, Object value, int limit) {
        return query(where, value == null ? Map.of() : Map.of("value", value), limit);
    }

    private List<DeliveryFailureCase> query(String where, Map<String, Object> parameters, int limit) {
        var select = entityManager.createNativeQuery("SELECT " + COLUMNS + " FROM ordering.delivery_failure_case c "
                + where);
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
        Map<UUID, Map<UUID, Integer>> units = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> lines = entityManager.createNativeQuery("""
                        SELECT c.id, l.order_line_id, l.quantity
                          FROM ordering.delivery_failure_case c
                          JOIN ordering.order_shipment_line l ON l.shipment_id = c.shipment_id
                         WHERE c.id IN (:ids)""")
                .setParameter("ids", ids).getResultList();
        for (Object[] line : lines) {
            units.computeIfAbsent((UUID) line[0], k -> new LinkedHashMap<>())
                    .merge((UUID) line[1], ((Number) line[2]).intValue(), Integer::sum);
        }
        Map<UUID, List<DeliveryFailureCase.Carton>> cartons = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> cartonRows = entityManager.createNativeQuery("""
                        SELECT case_id, lpn, sku, lot_number, quantity, condition
                          FROM ordering.delivery_failure_case_carton WHERE case_id IN (:ids) ORDER BY case_id, lpn""")
                .setParameter("ids", ids).getResultList();
        for (Object[] carton : cartonRows) {
            cartons.computeIfAbsent((UUID) carton[0], k -> new ArrayList<>()).add(new DeliveryFailureCase.Carton(
                    (String) carton[1], (String) carton[2], (String) carton[3], ((Number) carton[4]).intValue(),
                    (String) carton[5]));
        }
        Map<UUID, List<com.stockflow.order.internal.domain.DeliveryFailureDecision>> decisions = decisionsOf(ids);
        return rows.stream().map(r -> gt(r, decisions, new DeliveryFailureCase((UUID) r[0], (UUID) r[1], (UUID) r[2], (UUID) r[3],
                (UUID) r[4], (String) r[5], (UUID) r[6], DeliveryFailureReason.valueOf((String) r[7]), (String) r[8],
                units.getOrDefault((UUID) r[0], Map.of()), cartons.getOrDefault((UUID) r[0], List.of()),
                instant(r[9]), DeliveryFailureCase.Status.valueOf((String) r[10]), (UUID) r[11], instant(r[12]),
                (String) r[13], (BigDecimal) r[14], (UUID) r[15], Boolean.TRUE.equals(r[16]), instant(r[17]),
                (UUID) r[18], (UUID) r[19], instant(r[20]), instant(r[21]), (UUID) r[22],
                r[24] == null ? null : DeliveryFailureReason.valueOf((String) r[24]), redelivery(r),
                ((Number) r[23]).longValue()).restoreReceiptAndBasis(instant(r[25]),
                r[26] == null ? null : DeliveryFailureCase.TerminationBasis.valueOf((String) r[26]))
                .restoreFee(r[33] == null ? null : DeliveryFailureCase.FeeState.valueOf((String) r[33]), instant(r[32]),
                        (BigDecimal) r[34], (UUID) r[35])
                .restoreWithdrawal(r[36] == null ? null : DeliveryFailureCase.WithdrawnReason.valueOf((String) r[36]),
                        instant(r[37]), instant(r[38])))).toList();
    }

    /** Columns 39-44 (P7a): what a GT case adds; a legacy row keeps none. */
    private static DeliveryFailureCase gt(Object[] r,
                                          Map<UUID, List<com.stockflow.order.internal.domain.DeliveryFailureDecision>>
                                                  decisions, DeliveryFailureCase failure) {
        if (Boolean.TRUE.equals(r[39])) {
            return failure;
        }
        return failure.restoreGt(r[40] == null ? null
                        : com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup.valueOf((String) r[40]),
                localDate(r[41]), localDate(r[42]),
                r[43] == null ? null : DeliveryFailureCase.ClosedReason.valueOf((String) r[43]), (UUID) r[44],
                decisions.getOrDefault((UUID) r[0], List.of()));
    }

    private static java.time.LocalDate localDate(Object value) {
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        return value instanceof java.time.LocalDate l ? l : null;
    }

    private static java.sql.Date date(java.time.LocalDate day) {
        return day == null ? null : java.sql.Date.valueOf(day);
    }

    /** Columns 27-31: a redelivery decided since PR 2, or null (OPEN, terminated, or decided before). */
    private static DeliveryFailureCase.Redelivery redelivery(Object[] r) {
        if (r[27] == null) {
            return null;
        }
        return new DeliveryFailureCase.Redelivery(RedeliveryMode.valueOf((String) r[27]), (UUID) r[28],
                (BigDecimal) r[29], (BigDecimal) r[30], (BigDecimal) r[31]);
    }

    private static Timestamp timestamp(Instant at) {
        return at == null ? null : Timestamp.from(at);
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
