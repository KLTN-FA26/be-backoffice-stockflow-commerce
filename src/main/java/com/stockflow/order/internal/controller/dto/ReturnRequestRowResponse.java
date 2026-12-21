package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One return in a list: the back-office queue, or a customer's own (where {@code customerId} is theirs).
 * {@code shipmentId}: the delivered shipment it is against (WF-05 TH-1), so a list of an order delivered in several can
 * tell its returns apart; null only for an order delivered without shipments.
 */
@Schema(name = "ReturnRequestRow")
public record ReturnRequestRowResponse(UUID id, String rmaNumber, UUID orderId, String orderNumber, UUID customerId,
                                       @Schema(example = "REQUESTED") String status, String reasonCode,
                                       String requestedResolution, String channel, Instant requestedAt,
                                       Instant returnDeadline, BigDecimal settlementAmount, BigDecimal refundedAmount,
                                       BigDecimal offsetAmount, String currency, boolean vatAdjustmentRequired,
                                       Instant closedAt, long version, UUID shipmentId,
                                       @Schema(description = "How a RESOLVED return ended (WF-05 Q-4): REFUNDED, "
                                               + "REFUSED (processed, no refund) or NOTHING_TO_REFUND; null before",
                                               allowableValues = {"REFUNDED", "REFUSED", "NOTHING_TO_REFUND"})
                                       String outcome,
                                       @Schema(description = "Whether a return receipt may be opened for it now "
                                               + "(WF-05 Q-11): approved and its refund not settled")
                                       boolean receiptOpenable,
                                       @Schema(description = "Whether a parcel of it is being counted on a DRAFT "
                                               + "return receipt now (WF-05 BE-23): the customer cannot withdraw it, "
                                               + "and goods-complete, refund proposal and approval answer 409 "
                                               + "RETURN_RECEIPT_DRAFT_OPEN, until the warehouse confirms or "
                                               + "cancels that receipt")
                                       boolean receiptDraftOpen,
                                       @Schema(description = "Why units that came back were not refunded (WF-05 "
                                               + "Q-4): the fixed reason code of the ReturnRefusalReason list, the "
                                               + "same the detail carries. On the customer's own list only once the "
                                               + "return is RESOLVED, and never the internal note; null when nothing "
                                               + "was withheld for a reason",
                                               example = "CUSTOMER_DAMAGE")
                                       String refusalReason,
                                       @Schema(description = "The customer's registered name, from one lookup for the "
                                               + "page, so the back-office list needs no customer call per row; null "
                                               + "on the customer's own list (it is theirs) and when the customer "
                                               + "record is gone")
                                       String customerName,
                                       @Schema(description = "The code the customer is known by; set where "
                                               + "customerName is", example = "0312345678")
                                       String customerCode,
                                       @Schema(description = "The warehouse the goods come back to: its order's, "
                                               + "where a return receipt for it is opened, from one lookup for the "
                                               + "page. Null on the customer's own list and when the order never "
                                               + "left a warehouse")
                                       UUID warehouseId,
                                       @Schema(description = "When Sales decided it (approved or refused); for an "
                                               + "AWAITING_RETURN return, since when the goods are waiting to be sent "
                                               + "back - what the customer's to-do list shows. Null before a decision",
                                               nullable = true)
                                       Instant decidedAt) {
}
