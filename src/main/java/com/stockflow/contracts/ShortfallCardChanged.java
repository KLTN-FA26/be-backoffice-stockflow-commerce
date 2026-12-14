package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * A "Giao thiếu N thùng" card was drawn up or moved (P7b; kltn-docs 17 §4.16, §5.8; 16 - the card in the customer's
 * chat): SENT, ANSWERED, EXECUTED, SUPERSEDED or EXPIRED. Published inside the order's transaction; carries ids only -
 * whoever shows the card reads it from {@code order :: api} ({@code AfterSalesCards.shortfall}).
 *
 * @param choice the direction chosen, when one is ({@code MAKE_UP_WITH_NEXT_BATCH}, {@code MAKE_UP_SEPARATE},
 *               {@code REDUCE}); a make-up EXECUTED is the warehouse's to deliver
 */
public record ShortfallCardChanged(UUID eventId, UUID cardId, UUID orderId, String orderNumber, UUID customerId,
                                   UUID shipmentId, String status, String choice, Instant occurredAt) {
}
