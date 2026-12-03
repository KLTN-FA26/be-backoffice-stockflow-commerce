package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * A delivery-failure case was opened or moved (kltn-docs 17 §4.15; CHAT-HOP-DONG D11.3, F14): opened when the carrier
 * reported the shipment back or its goods were received, decided (deliver again, cancel the rest), delivered again,
 * withdrawn back to OPEN, or closed by the system. Published inside the order's transaction, after its lock; carries ids
 * and codes only - whoever shows the case reads it from {@code order :: api} ({@code AfterSalesCards}), never from this.
 *
 * @param eventId     this publication's own id, for a listener to know a redelivery
 * @param status      the case's status after the move: {@code OPEN}, {@code REDELIVERY}, {@code REDELIVERED},
 *                    {@code CANCELLED}
 * @param occurredAt  when it moved
 */
public record DeliveryFailureCaseChanged(UUID eventId, UUID caseId, UUID orderId, String orderNumber, UUID customerId,
                                         String status, Instant occurredAt) {
}
