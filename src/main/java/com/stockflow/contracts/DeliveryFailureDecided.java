package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Sales recorded a decision on a delivery failure case (P7a; kltn-docs 17 §4.15 step 64, §5.7; 15 BR-35). Published
 * inside the order's transaction, after its lock, for whoever follows the money (P8) and the notices: a redelivery's
 * fee item was opened at the decision already ({@code feeInstallmentId}), so a listener only reads it.
 *
 * @param decision         {@code REDELIVER_SEPARATE}, {@code REDELIVER_WITH_NEXT_BATCH}, {@code REDELIVER_NEW_ADDRESS},
 *                         {@code HOLD_FOR_CUSTOMER} or {@code TERMINATE}
 * @param faultGroup       {@code CUSTOMER} or {@code SELLER}
 * @param feeNet           the redelivery fee before VAT, 0 when none
 * @param feeTax           its VAT
 * @param feeInstallmentId the FAILED_TRIP_FEE item opened for it; null with no fee
 * @param replyDueOn       the end of the customer's answer period (GT-4), for a reminder
 */
public record DeliveryFailureDecided(UUID eventId, UUID caseId, UUID decisionId, int seq, UUID orderId,
                                     String orderNumber, UUID customerId, UUID shipmentId, UUID deliveryBatchId,
                                     String decision, String faultGroup, BigDecimal feeNet, BigDecimal feeTax,
                                     UUID feeInstallmentId, LocalDate replyDueOn, UUID decidedBy, boolean onBehalf,
                                     Instant decidedAt) {
}
