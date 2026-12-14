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
     * The same, choosing where the cartons go (decided 2026-12-04, kltn-docs 07 §4.1): to a STAGING area of the
     * warehouse, or - {@code toStaging} false - to its dispatch area. The cartons are chosen nearest that place among
     * those received the same day, and the pick task opened afterwards takes it as its default. The other two forms
     * choose nothing and keep the order's last choice (the dispatch area when none was ever made).
     *
     * @param stagingLocationCode the STAGING area when {@code toStaging}; null: the warehouse's only active one
     * @throws com.stockflow.common.error.BusinessException 422 {@code STAGING_AREA_INVALID}, and what
     *         {@link #release(UUID, UUID, UUID, UUID)} throws
     */
    OrderSummary release(UUID orderId, UUID warehouseId, UUID deliveryBatchId, boolean toStaging,
                         String stagingLocationCode, UUID releasedBy);

    /**
     * What the person about to release the order should know, never a reason to refuse it (WF4-OVERDUE-WARN): the
     * customer has an installment overdue (15 §4.3 step 9, 11), as {@code creditWarning} warns when a contract is sent
     * (15 BR-11). Read when the release dialog opens; the release itself proceeds whatever it says.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} (no such order)
     */
    ReleaseWarnings releaseWarnings(UUID orderId);

    /**
     * Flow audit L2 / L7: whether the warehouse may release the order now, and if not why - the same routing and checks
     * as {@link #release}, read without throwing, so the order page shows "Xuất kho" only when it would pass. Warnings
     * ({@link #releaseWarnings}) never make it false.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} (no such order)
     */
    ReleaseReadiness readiness(UUID orderId);

    /**
     * {@link #readiness} of each order of a warehouse (or of any, {@code warehouseIds} null) that could be releasable
     * now - CONFIRMED, AWAITING_STOCK or PARTIALLY_FULFILLED with a shipping warehouse - looking at no more than
     * {@code candidates} of them, earliest signed first; the warehouse manager's work row "Đợt giao đủ hàng, chờ xuất
     * kho". Keyed by order id, in that order.
     */
    java.util.Map<UUID, ReleaseReadiness> readinessOfCandidates(java.util.Collection<UUID> warehouseIds,
                                                                 int candidates);

    /**
     * @param releasable     the release would pass its checks now
     * @param reason         null when releasable; else the release's own refusal code (ORDER_STOCK_NOT_HELD,
     *                       DELIVERY_BATCH_NOT_NEXT, DELIVERY_BATCH_ALL_RELEASED, DELIVERY_FAILURE_*,
     *                       ORDER_PRINT_GOODS_NOT_RECEIVED, ORDER_INVALID_TRANSITION) or one of this view's:
     *                       {@link #NOT_CONFIRMED}, {@link #ON_HOLD}, {@link #STATUS_NOT_RELEASABLE},
     *                       {@link #NO_SHIPPING_WAREHOUSE}
     * @param kind           what the release would let go ({@link ReleasePlan#kind}); null before that is known
     * @param deliveryBatchId the batch it would release; null for an order released whole
     * @param neededCartons  the cartons of that batch (of every line for an order released whole); null when not counted
     * @param heldCartons    of them, held at the shipping warehouse (or picked); null when not counted
     * @param warehouseId    the warehouse it would be released from; null when none is chosen
     */
    record ReleaseReadiness(boolean releasable, String reason, String kind, UUID deliveryBatchId, Integer batchSeq,
                            Integer neededCartons, Integer heldCartons, UUID warehouseId) {
        public static final String NOT_CONFIRMED = "ORDER_NOT_CONFIRMED";
        public static final String ON_HOLD = "ORDER_ON_HOLD";
        public static final String STATUS_NOT_RELEASABLE = "ORDER_STATUS_NOT_RELEASABLE";
        public static final String NO_SHIPPING_WAREHOUSE = "NO_SHIPPING_WAREHOUSE";

        static ReleaseReadiness blocked(String reason) {
            return new ReleaseReadiness(false, reason, null, null, null, null, null, null);
        }
    }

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
     * @param makeUpCardIds     P7c: the "Giao thiếu N thùng" cards whose make-up deliveries are released - alone
     *                          ({@link #MAKE_UP}: one, of {@code deliveryBatchId}, the old batch), or with the batch
     *                          (BATCH, REDELIVERY_WITH_NEXT_BATCH: those riding with it and held in full)
     */
    record ReleasePlan(String kind, UUID deliveryBatchId, Integer batchSeq, java.util.List<UUID> redeliveryCaseIds,
                       java.util.List<String> receiptNumbers, String blockedBy, UUID warehouseId,
                       java.util.List<UUID> makeUpCardIds) {
        public static final String ORDER = "ORDER";
        public static final String BATCH = "BATCH";
        public static final String REDELIVERY = "REDELIVERY";
        public static final String REDELIVERY_WITH_NEXT_BATCH = "REDELIVERY_WITH_NEXT_BATCH";
        /** P7c (17 §4.16 step 74): a make-up delivery released on its own, as soon as its stock is held. */
        public static final String MAKE_UP = "MAKE_UP";

        public ReleasePlan {
            makeUpCardIds = makeUpCardIds == null ? java.util.List.of() : java.util.List.copyOf(makeUpCardIds);
        }

        /** Without make-up deliveries. */
        public ReleasePlan(String kind, UUID deliveryBatchId, Integer batchSeq, java.util.List<UUID> redeliveryCaseIds,
                           java.util.List<String> receiptNumbers, String blockedBy, UUID warehouseId) {
            this(kind, deliveryBatchId, batchSeq, redeliveryCaseIds, receiptNumbers, blockedBy, warehouseId,
                    java.util.List.of());
        }

        /** The same plan, with the make-ups released along. */
        public ReleasePlan withMakeUps(java.util.List<UUID> cards) {
            return new ReleasePlan(kind, deliveryBatchId, batchSeq, redeliveryCaseIds, receiptNumbers, blockedBy,
                    warehouseId, cards);
        }
    }
}
