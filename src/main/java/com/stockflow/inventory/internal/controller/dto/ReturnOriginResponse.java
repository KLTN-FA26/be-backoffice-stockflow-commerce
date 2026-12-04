package com.stockflow.inventory.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * Where a returned carton came from (WF-05; kltn-docs 17 §4.15, 20 §4.4, 05 §4.4): the return receipt it came back into
 * quarantine on - read from the carton's own ledger, never guessed from its SKU - with that receipt's order, the
 * shipment the carrier brought back or the return request, and the shipment's delivery failure case.
 */
@Schema(description = "The return receipt a carton came back into quarantine on, and what it received")
public record ReturnOriginResponse(
        UUID returnReceiptId,
        @Schema(nullable = true) String returnReceiptNumber,
        @Schema(nullable = true) UUID orderId,
        @Schema(nullable = true) String orderNumber,
        @Schema(description = "The shipment the carrier brought back (RTO); null for a return request's receipt",
                nullable = true) UUID shipmentId,
        @Schema(nullable = true) String shipmentCode,
        @Schema(nullable = true) UUID returnRequestId,
        @Schema(nullable = true) String rmaNumber,
        @Schema(description = "The shipment's delivery failure case, when it has one", nullable = true)
        UUID deliveryFailureCaseId,
        @Schema(description = "OPEN, REDELIVERY, REDELIVERED or CANCELLED", nullable = true)
        String deliveryFailureCaseStatus,
        @Schema(description = "When the receipt was confirmed", nullable = true) Instant receivedAt) {
}
