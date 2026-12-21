package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What the chat's after-sales cards show (CHAT-HOP-DONG D11.1-D11.3): a cancellation request, a return request and a
 * delivery-failure case as the customer may see them - read from the order module when the card is drawn, never built
 * from the event that said something moved. Nothing here acts: the decisions are the order module's (16 BR-03), and no
 * internal note, carton list or producer is shown.
 */
public interface AfterSalesCards {

    /**
     * A cancellation request.
     *
     * @param status         {@code PENDING}, {@code APPROVED}, {@code REJECTED} or {@code EXPIRED}
     * @param decisionNote   what the customer reads of the decision (a rejection's reason, why it expired); null while
     *                       pending
     * @param retainedAmount what an approval kept for work already done; null unless approved with something kept
     */
    record CancellationCard(UUID requestId, UUID orderId, String orderNumber, UUID customerId, String status,
                            String reasonCode, Instant requestedAt, Instant decidedAt, String decisionNote,
                            BigDecimal retainedAmount, String currency) {
    }

    /**
     * A return request.
     *
     * @param status         the return's status ({@code REQUESTED} ... {@code RESOLVED}, {@code REJECTED},
     *                       {@code CANCELLED}, {@code EXPIRED})
     * @param refundedAmount what was settled for it; null until settled
     */
    record ReturnCard(UUID returnRequestId, String rmaNumber, UUID orderId, String orderNumber, UUID customerId,
                      String status, Instant returnDeadline, List<ReturnLine> lines, BigDecimal refundedAmount,
                      String currency, Instant updatedAt) {
    }

    /** One line of a return: the SKU, the units asked for and approved (null until decided). */
    record ReturnLine(String sku, int requestedQuantity, Integer approvedQuantity) {
    }

    /**
     * A delivery-failure case.
     *
     * @param status                {@code OPEN}, {@code REDELIVERY}, {@code REDELIVERED}, {@code CANCELLED}
     * @param redeliveryMode        {@code ALONE} (a trip of its own) or {@code WITH_BATCH}; null until decided
     * @param travelsWithBatchSeq   the batch the goods ride with, {@code WITH_BATCH} only
     * @param feeGross              the redelivery fee with VAT; null until decided - on a GT case until the Accountant
     *                              entered it above 0, and once Sales' withdrawal cancelled it
     * @param shipmentId            the shipment that came back
     * @param redeliveredShipmentId the shipment that carried the goods again; null until then
     * @param awaitingReceipt       audit D3: the goods are still on their way back - no return receipt yet - on a case
     *                              not closed; Sales may only terminate meanwhile, a redelivery waits for the receipt
     * @param dueAt                 audit D3: when the customer's answer period ends (Sales decide by then), on a case
     *                              awaiting a decision once the goods are back; null otherwise - the period starts at
     *                              the receipt
     */
    record DeliveryFailureCard(UUID caseId, UUID orderId, String orderNumber, UUID customerId, UUID shipmentId,
                               String status, String reasonCode, String redeliveryMode, Integer travelsWithBatchSeq,
                               BigDecimal feeGross, String currency, UUID redeliveredShipmentId, Instant updatedAt,
                               boolean awaitingReceipt, Instant dueAt, String shipmentCode, Integer deliveryBatchSeq,
                               String decision, java.time.LocalDate replyDueOn) {

        /**
         * P7a: as the customer may read it - the shipment's code and batch, the direction of the decision in force
         * ({@code REDELIVER_SEPARATE} ... {@code TERMINATE}) and the last day to answer; never whose fault Sales found nor
         * their basis (16 BR-07).
         */
        public DeliveryFailureCard(UUID caseId, UUID orderId, String orderNumber, UUID customerId, UUID shipmentId,
                                   String status, String reasonCode, String redeliveryMode,
                                   Integer travelsWithBatchSeq, BigDecimal feeGross, String currency,
                                   UUID redeliveredShipmentId, Instant updatedAt, boolean awaitingReceipt,
                                   Instant dueAt) {
            this(caseId, orderId, orderNumber, customerId, shipmentId, status, reasonCode, redeliveryMode,
                    travelsWithBatchSeq, feeGross, currency, redeliveredShipmentId, updatedAt, awaitingReceipt, dueAt,
                    null, null, null, null);
        }

        /** Without the receipt and the answer period. */
        public DeliveryFailureCard(UUID caseId, UUID orderId, String orderNumber, UUID customerId, UUID shipmentId,
                                   String status, String reasonCode, String redeliveryMode,
                                   Integer travelsWithBatchSeq, BigDecimal feeGross, String currency,
                                   UUID redeliveredShipmentId, Instant updatedAt) {
            this(caseId, orderId, orderNumber, customerId, shipmentId, status, reasonCode, redeliveryMode,
                    travelsWithBatchSeq, feeGross, currency, redeliveredShipmentId, updatedAt, false, null, null, null,
                    null, null);
        }
    }

    Optional<CancellationCard> cancellation(UUID requestId);

    Optional<ReturnCard> returnRequest(UUID returnRequestId);

    Optional<DeliveryFailureCard> deliveryFailure(UUID caseId);

    /**
     * P7b (17 §4.16, §5.8): a "Giao thiếu N thùng" card as the customer may see it - the shipment, the cartons missing
     * per line and why, the threshold, the directions open and Sales' choice (information only since GT-43); never an
     * LPN, an incident, an internal note or a member of staff (16 BR-07). Empty for no such card.
     */
    Optional<ShortfallCardView> shortfall(UUID cardId);

    /** A shortfall card, the customer's view (contract {@code ShortfallCardResponse} without staff names). */
    record ShortfallCardView(UUID cardId, String code, UUID orderId, String orderNumber, UUID customerId,
                             UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Integer deliveryBatchSeq,
                             java.time.LocalDate deliveredOn, String status, int missingCartons,
                             Integer thresholdPercent, Integer thresholdCartons, boolean aboveThreshold,
                             boolean legacyContract, java.util.List<ShortfallLine> lines,
                             java.util.List<ShortfallOption> options, String choice, String choiceSource,
                             Instant chosenAt, UUID chosenBy, java.time.LocalDate chooseDueOn, Instant executedAt,
                             UUID executedBy, UUID makeUpShipmentId, UUID reductionId, Instant reductionReversedAt,
                             long version, Instant updatedAt, String makeUpShipmentCode,
                             Integer makeUpTravelsWithBatchSeq, Instant makeUpReleasedAt,
                             boolean makeUpSwitchedToSeparate) {
    }

    /** One order line's shortfall: what the shipment carried, what was received, what is missing and why. */
    record ShortfallLine(UUID orderLineId, String sku, String productName, int shipmentCartons, int receivedCartons,
                         int missingCartons, java.util.List<String> reasons) {
    }

    /**
     * A direction open to Sales on a card waiting for them (GT-43): {@code MAKE_UP_WITH_NEXT_BATCH} (with the batch's
     * seq and id), {@code MAKE_UP_SEPARATE}, {@code REDUCE}.
     */
    record ShortfallOption(String choice, boolean available, Integer targetBatchSeq, UUID targetBatchId) {
    }
}
