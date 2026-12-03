package com.stockflow.order.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Where a production order stands, as the chat's progress card shows it to the customer (CHAT-HOP-DONG D11.4 [OWNER]
 * O9; 16 §1 "báo tiến độ sản xuất"): customer-safe milestones only - no producer, no cost (17 BR-36).
 */
public interface ProductionProgressCards {

    /**
     * @param stage                  {@code ORDERED}, {@code SAMPLE_PENDING}, {@code PRINTING}, {@code PARTLY_ARRIVED},
     *                               {@code ARRIVED} or {@code STOPPED}
     * @param batchSeq               the delivery batch it is made for; null when the order has none
     * @param expectedCompletionDate the producer's expected day; null when none was given
     */
    record Card(UUID productionOrderId, String productionOrderCode, UUID orderId, String orderNumber, UUID customerId,
                Integer batchSeq, String stage, LocalDate expectedCompletionDate, int cartonsOrdered,
                int cartonsReceived, Instant updatedAt) {
    }

    /** The card of a production order sent to its producer; empty before it was sent, or for none. */
    Optional<Card> card(UUID productionOrderId);
}
