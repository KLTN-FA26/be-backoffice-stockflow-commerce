package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A refund Accounting recorded of what a delivery failure case owed back (round 4 R4-4), and its void when it was
 * recorded by mistake (round 5 m5-3) - so the screen can show what was recorded before voiding one.
 */
@Schema(name = "DeliveryFailureFeeRefund")
public record DeliveryFailureFeeRefundResponse(
        UUID id,
        UUID caseId,
        @Schema(description = "VND") BigDecimal amount,
        LocalDate refundedOn,
        @Schema(description = "Bank reference or voucher number") String reference,
        @Schema(nullable = true) String note,
        UUID recordedBy,
        Instant recordedAt,
        @Schema(nullable = true, description = "Null unless voided") Instant voidedAt,
        @Schema(nullable = true) UUID voidedBy,
        @Schema(nullable = true) String voidReason
) {
}
