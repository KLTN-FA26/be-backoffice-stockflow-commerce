package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * An order's installments and where they stand (4B-6, kltn-docs 15 §5.2): the payment status is worked out from the
 * installments not cancelled, never stored.
 */
@Schema(name = "OrderInstallments")
public record OrderInstallmentsResponse(UUID orderId, String orderNumber, String contractNumber,
                                        @Schema(allowableValues = {"UNPAID", "PARTIALLY_PAID", "PAID"},
                                                description = "Null when every installment is cancelled")
                                        String paymentStatus,
                                        BigDecimal total, BigDecimal paid, BigDecimal outstanding,
                                        @Schema(description = "Every installment due on signing is paid (15 BR-07)")
                                        boolean onSigningPaid,
                                        @Schema(description = "What the installments paid before delivery still owe "
                                                + "(BR-08)")
                                        BigDecimal beforeDeliveryUnpaid,
                                        @Schema(description = "What must be paid before goods may leave: before "
                                                + "delivery and on signing (BR-07, BR-08)")
                                        BigDecimal dueBeforeHandover,
                                        String currency,
                                        List<InstallmentResponse> installments,
                                        @Schema(description = "D50: what the company bears of the fees kept with the "
                                                + "order's cancellation or closures of the rest - the customer is "
                                                + "charged none of it, and it is in no installment. The accountant "
                                                + "reads it as \"Phí do công ty chịu\"; 0 for none. Staff only: null "
                                                + "on the customer's own view", nullable = true)
                                        BigDecimal feeBorneByCompany) {
    public OrderInstallmentsResponse withReceivedUnderReview(java.util.Map<UUID, BigDecimal> received) {
        return new OrderInstallmentsResponse(orderId, orderNumber, contractNumber, paymentStatus, total, paid,
                outstanding, onSigningPaid, beforeDeliveryUnpaid, dueBeforeHandover, currency,
                installments.stream().map(i -> i.withReceivedUnderReview(
                        received.getOrDefault(i.installmentId(), BigDecimal.ZERO))).toList(), feeBorneByCompany);
    }

    /** {@link InstallmentResponse#withHandoverGrant} of every installment. */
    public OrderInstallmentsResponse withHandoverGrants(java.util.Map<UUID, UUID> liveGrantByBatch) {
        return new OrderInstallmentsResponse(orderId, orderNumber, contractNumber, paymentStatus, total, paid,
                outstanding, onSigningPaid, beforeDeliveryUnpaid, dueBeforeHandover, currency,
                installments.stream().map(i -> i.withHandoverGrant(liveGrantByBatch)).toList(), feeBorneByCompany);
    }
}
