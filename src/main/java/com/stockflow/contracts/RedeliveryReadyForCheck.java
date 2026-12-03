package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * WF-05 redelivery (team decision 2026-12-03): goods that came back were released to be delivered again on a trip of
 * their own while every carton still waits in the dispatch area it came back to - they skip picking. Fulfillment opens
 * the case's task with each carton taken where it waits, so the order is straight at the carton check (kltn-docs 17
 * §4.15). Published in the release's transaction, after the order's lock; delivered after its commit.
 *
 * @param eventId     this publication's own id
 * @param caseId      the delivery failure case released
 * @param warehouseId the warehouse the goods came back to, and leave from again
 * @param releasedBy  who released it: Sales at their decision, or the warehouse manager - named on the task
 * @param occurredAt  when it was released
 */
public record RedeliveryReadyForCheck(UUID eventId, UUID orderId, String orderNumber, UUID caseId, UUID warehouseId,
                                      UUID releasedBy, Instant occurredAt) {
}
