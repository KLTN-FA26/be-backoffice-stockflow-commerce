package com.stockflow.order.internal.domain;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for {@link DeliveryFailureCase} (WF-05 fix plan, sections 2-3), and for the holds taken for a case:
 * the units of the returned shipment held for the order again. Every write is made under the order's row lock, which
 * the caller takes first (orders, then everything of the order).
 */
public interface DeliveryFailureCases {

    /** A hold taken for a case - a SKU reservation, or an allocation after release - and the line it stands for. */
    record Hold(UUID reservationId, UUID caseId, UUID orderLineId) {
    }

    DeliveryFailureCase save(DeliveryFailureCase failure);

    Optional<DeliveryFailureCase> find(UUID id);

    /**
     * WF-05 redelivery (team decision 2026-12-03): the case was released on a trip of its own with every carton still in
     * the dispatch area - picked where it waits, the order straight at the carton check. Written once, in the release's
     * transaction ({@code ck_delivery_failure_case_straight_to_check}).
     */
    void releasedStraightToCheck(UUID caseId);

    /** Of {@code caseIds}, the ones released straight to the carton check ({@link #releasedStraightToCheck}). */
    java.util.Set<UUID> straightToCheck(Collection<UUID> caseIds);

    /** The case of a returned shipment, if its goods were received back. */
    Optional<DeliveryFailureCase> findByShipment(UUID shipmentId);

    /**
     * The cases whose goods {@code shipmentId} carried again (redelivery spec PR 2): at most one, the column is unique,
     * but a list reads as "none" without a special case.
     */
    List<DeliveryFailureCase> findByRedeliveryShipment(UUID shipmentId);

    /**
     * WF-05 BE-13: cartons of a later return receipt of the case's shipment, added to the case - whatever its status,
     * the cartons being a record of what came back (append-only). A carton the case lists already (an event seen again)
     * is left as it is.
     *
     * @return how many were added
     */
    int appendCartons(UUID caseId, java.util.List<DeliveryFailureCase.Carton> cartons);

    /** The order's cases, oldest first. */
    List<DeliveryFailureCase> ofOrder(UUID orderId);

    /**
     * Cases in {@code status} (any when null), newest first (WF-05: most are records the system closed).
     * {@code warehouses} not null keeps
     * the cases whose goods came back to one of them - empty keeps none (a caller limited to warehouses and assigned
     * none sees nothing, never everything).
     */
    default List<DeliveryFailureCase> list(DeliveryFailureCase.Status status, Collection<UUID> warehouses, int limit) {
        return list(status, warehouses, null, limit);
    }

    /**
     * The same, also kept to the cases of orders of one of {@code customers} when it is not null (role screens Q-6: the
     * customers the caller answers for). The order's customer is read in this schema; the ids come from
     * {@code customer :: api}, whose schema is not joined.
     *
     * @throws IllegalArgumentException for an empty {@code customers}: a caller who answers for no customer is
     *         answered without a read
     */
    default List<DeliveryFailureCase> list(DeliveryFailureCase.Status status, Collection<UUID> warehouses,
                                           Collection<UUID> customers, int limit) {
        return list(status, warehouses, customers, null, limit);
    }

    /**
     * Redelivery spec R3: a case past the days its customer had to answer - OPEN, its shipment's units owed again,
     * and {@code now} at or after the start of the day following the last of them (Asia/Ho_Chi_Minh), counted from the
     * case's opening; the days are the order's contract's, or {@code defaultReplyDays} for a contract without the
     * clause.
     */
    record Overdue(java.time.Instant now, int defaultReplyDays) {
    }

    /** The same, kept to the overdue cases when {@code overdue} is not null. */
    List<DeliveryFailureCase> list(DeliveryFailureCase.Status status, Collection<UUID> warehouses,
                                   Collection<UUID> customers, Overdue overdue, int limit);

    /**
     * How many cases {@link #list(DeliveryFailureCase.Status, Collection, Collection, int)} keeps under the same
     * filters, with no limit (role screens Q-7: the tile's count, where the list is capped).
     */

    default long count(DeliveryFailureCase.Status status, Collection<UUID> warehouses, Collection<UUID> customers) {
        return count(status, warehouses, customers, null);
    }

    /** The same, kept to the overdue cases when {@code overdue} is not null. */
    long count(DeliveryFailureCase.Status status, Collection<UUID> warehouses, Collection<UUID> customers,
               Overdue overdue);

    /**
     * The orders with a case that still wants its goods held - OPEN, or to be delivered again and not released yet -
     * oldest case first: the first served when stock is put away.
     */
    default List<UUID> ordersWantingGoodsHeld() {
        return ordersWantingGoodsHeld(null);
    }

    /**
     * The same, limited to cases whose goods that came back include one of {@code skus} (null: any SKU) - WF-05 review
     * F14: stock of one SKU locks only the orders whose returned goods it can serve.
     */
    List<UUID> ordersWantingGoodsHeld(Collection<String> skus);

    /**
     * The cases released to be delivered again (REDELIVERY, {@code released_at} set) of PARTIALLY_FULFILLED orders,
     * at {@code warehouseId} (any when null) - kltn-docs 17 §4.15 step 65: what a redelivery pick is opened for. A
     * case handed over is REDELIVERED and no longer one of them.
     */
    List<com.stockflow.order.api.ReleasedRedeliveryOfOrder> releasedRedeliveriesOfPartiallyFulfilled(UUID warehouseId);

    /**
     * By shipment id, the id and status of the case of each of {@code shipmentIds} that has one (one per shipment,
     * {@code uk_delivery_failure_case_shipment}) - for the cartons that came back on it. One read.
     */
    java.util.Map<UUID, ShipmentCase> casesOfShipments(Collection<UUID> shipmentIds);

    /** The case of a shipment that came back, as the warehouse names it. */
    record ShipmentCase(UUID caseId, DeliveryFailureCase.Status status) {
    }

    /**
     * RTM-RETURNED: orders a shipment of which came back, waiting for the refund of what it closed - RETURNED with
     * nothing delivered, or PARTIALLY_FULFILLED with every other shipment delivered - oldest return first.
     */
    List<UUID> ordersReturnedByCancellation(int skip, int limit);

    /** Whether the order has a case its settlement waits for: any not closed. */
    boolean hasUndecided(UUID orderId);

    List<Hold> holdsOf(UUID caseId);

    /** The holds were taken for {@code caseId}'s units of {@code orderLineId}. */
    void recordHolds(UUID caseId, UUID orderLineId, Collection<UUID> reservationIds);

    /** The holds that replaced {@code replaced} (its allocations at release) stand for the same case and line. */
    void carry(UUID replaced, Collection<UUID> replacements);

    /**
     * WF-05 redelivery review round 3/4: the cases still owing a customer back what was paid on a redelivery fee item
     * cancelled since ({@code redelivery_fee_refund_owed} above 0), newest first - Accounting's worklist. Null
     * {@code warehouses} / {@code customers}: no limit; empty: none.
     */
    List<DeliveryFailureCase> withRefundOwed(Collection<UUID> warehouses, Collection<UUID> customers, int limit);

    /**
     * Owner decision 18/12/2026: the GT cases with a decision in force whose redelivery fee the Accountant has still to
     * enter, oldest decision first - Accounting's worklist. Null {@code warehouses}: no limit; empty: none.
     */
    List<DeliveryFailureCase> withFeePending(Collection<UUID> warehouses, int limit);

    /**
     * Round 4 R4-4: Accounting refunded what a case owed back, outside the system; round 5 m5-3: voided with why when
     * recorded by mistake ({@code voidedAt} null otherwise).
     */
    record FeeRefund(UUID id, UUID caseId, java.math.BigDecimal amount, java.time.LocalDate refundedOn, String reference,
                     String note, UUID recordedBy, java.time.Instant recordedAt, java.time.Instant voidedAt,
                     UUID voidedBy, String voidReason) {

        /** Recorded now, not voided. */
        public FeeRefund(UUID id, UUID caseId, java.math.BigDecimal amount, java.time.LocalDate refundedOn,
                         String reference, String note, UUID recordedBy, java.time.Instant recordedAt) {
            this(id, caseId, amount, refundedOn, reference, note, recordedBy, recordedAt, null, null, null);
        }
    }

    /** Round 5 m5-3: voids refund {@code refundId}, recorded by mistake - append-only. */
    void voidFeeRefund(UUID refundId, String reason, UUID by, java.time.Instant at);

    /** Records {@code refund} - append-only. */
    void recordFeeRefund(FeeRefund refund);

    /** The refunds recorded for a case, oldest first. */
    List<FeeRefund> feeRefundsOf(UUID caseId);
}
