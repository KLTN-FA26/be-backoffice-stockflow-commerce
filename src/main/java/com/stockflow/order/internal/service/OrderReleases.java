package com.stockflow.order.internal.service;

import com.stockflow.order.api.OrderSummary;

import java.util.UUID;

/**
 * Release of an order by the warehouse manager of the warehouse (SCRUM-423, 17 BR-03). Not on {@code order :: api}: only this
 * module's controller drives it; other modules learn of it from {@code OrderReleased}.
 */
public interface OrderReleases {

    /**
     * Release a CONFIRMED order (confirmed by its contract's installments on signing) - or an order of a contract
     * AWAITING_STOCK whose stock is now all held (4A-6) - from a warehouse: to READY_TO_FULFILL, every line allocated on
     * bins of that warehouse.
     *
     * @throws com.stockflow.common.error.BusinessException {@code WAREHOUSE_NOT_FOUND},
     *         {@code ORDER_PRINT_GOODS_NOT_RECEIVED} (a legacy print line - a blank with a design snapshot - whose goods
     *         were never received; QD-16), {@code ORDER_STOCK_NOT_HELD},
     *         {@code CONFLICT} (not in a releasable status)
     */
    OrderSummary release(UUID orderId, UUID warehouseId, UUID releasedBy);

    /**
     * 4B-8 (17 §4.5, BR-03, BR-29): the same for an order with a signed delivery schedule - its next delivery batch.
     *
     * @param deliveryBatchId the batch the caller means to release; null: the next one, whichever it is
     * @throws com.stockflow.common.error.BusinessException {@code DELIVERY_BATCH_NOT_NEXT} for another batch, or while
     *         the batch before the next still has goods to hand over; {@code DELIVERY_BATCH_ALL_RELEASED} when every
     *         batch is released already; {@code ORDER_STOCK_NOT_HELD} for a batch not held
     *         in full
     */
    OrderSummary release(UUID orderId, UUID warehouseId, UUID deliveryBatchId, UUID releasedBy);

    /**
     * What the person about to release the order should know, never a reason to refuse it (WF4-OVERDUE-WARN): the
     * customer has an installment overdue (15 §4.3 step 9, 11), as {@code creditWarning} warns when a contract is sent
     * (15 BR-11). Read when the release dialog opens; the release itself proceeds whatever it says.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} (no such order)
     */
    ReleaseWarnings releaseWarnings(UUID orderId);

    /** @param outcome OVERDUE: the customer owes something overdue */
    record CreditWarning(String outcome) {
        public static final String OVERDUE = "OVERDUE";
    }

    /**
     * @param creditWarning set only when the customer has something overdue
     * @param plan          what the release would release now (review A2); never null from the service
     */
    record ReleaseWarnings(CreditWarning creditWarning, ReleasePlan plan) {

        public ReleaseWarnings(CreditWarning creditWarning) {
            this(creditWarning, null);
        }
    }

    /**
     * WF-05 redelivery review A2: what one release of the order lets go, read when the dialog opens.
     *
     * @param kind              {@link #ORDER} (an order without a schedule, whole), {@link #BATCH} (the next delivery
     *                          batch), {@link #REDELIVERY} (goods that came back, delivered again on a trip of their own)
     *                          or {@link #REDELIVERY_WITH_NEXT_BATCH} (the goods of every case riding with the next batch,
     *                          and that batch, in one step)
     * @param deliveryBatchId   the batch released (BATCH, REDELIVERY_WITH_NEXT_BATCH) or delivered again (REDELIVERY)
     * @param batchSeq          its number on the schedule
     * @param redeliveryCaseIds the delivery failure cases whose goods are released
     * @param receiptNumbers    their return receipts, in the same order
     * @param blockedBy         the error code the release would answer now - DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT,
     *                          DELIVERY_FAILURE_DECISION_PENDING, DELIVERY_FAILURE_BATCH_IN_FLIGHT, DELIVERY_BATCH_NOT_NEXT,
     *                          DELIVERY_BATCH_ALL_RELEASED - or null; a hold, stock or warehouse refusal is not foretold
     * @param warehouseId       review round 2 N2: the warehouse to release from - the one the returned goods came back
     *                          to for a redelivery, the order's shipping warehouse otherwise; null when none is chosen
     */
    record ReleasePlan(String kind, UUID deliveryBatchId, Integer batchSeq, java.util.List<UUID> redeliveryCaseIds,
                       java.util.List<String> receiptNumbers, String blockedBy, UUID warehouseId) {
        public static final String ORDER = "ORDER";
        public static final String BATCH = "BATCH";
        public static final String REDELIVERY = "REDELIVERY";
        public static final String REDELIVERY_WITH_NEXT_BATCH = "REDELIVERY_WITH_NEXT_BATCH";
    }
}
