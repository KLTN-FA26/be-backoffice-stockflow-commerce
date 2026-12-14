package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Sales decided to keep the goods of a failed delivery until the customer names a day (P7a; GT-6, TT-6): the case waits
 * with no deadline, and the installments tied to the shipment's delivery batch fall due from the decision day - money
 * paid ahead of an invoice, which payment (P8) works out from this fact.
 *
 * @param deliveryBatchId the batch whose installments fall due; null for an order without batches
 * @param dueFrom         the decision day, Asia/Ho_Chi_Minh
 */
public record HoldForCustomerDecided(UUID eventId, UUID caseId, UUID decisionId, UUID orderId, String orderNumber,
                                     UUID customerId, UUID deliveryBatchId, LocalDate dueFrom, UUID decidedBy,
                                     Instant decidedAt) {
}
