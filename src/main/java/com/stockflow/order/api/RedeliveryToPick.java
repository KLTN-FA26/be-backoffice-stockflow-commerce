package com.stockflow.order.api;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Goods of a shipment that came back, released to the warehouse to be delivered again (WF-05 fix plan, section 2;
 * kltn-docs 09 §4.3): one pick task picks them, as one picks a released delivery batch ({@link ReleasedBatch}) - a
 * second pick of an order and batch that were picked once already.
 *
 * @param caseId              the delivery failure case Sales decided: the pick names it
 * @param deliveryBatchId     the batch the returned shipment carried; null for an order without a delivery schedule
 * @param holdIds             the allocations it stands for - only these are picked, not the order's other holds
 * @param units               the units it delivers again, per order line: what the carton check expects of the task
 * @param travelsWithBatchId  WF-05 redelivery spec R2b: the order's next batch the goods ride with, released with them
 *                            and loaded on the same vehicle; null for a trip of its own
 * @param travelsWithBatchSeq that batch's seq; null with it
 * @param makeUp              P7c: {@code caseId} is a "Giao thiếu N thùng" card's id, not a failure case's - the make-up
 *                            delivery of the missing cartons of its batch (17 §4.16 step 74), picked, checked and handed
 *                            over the same way; the pick names it in {@code make_up_card_id}
 * @param releasedAt          when this redelivery was released; null when not known (a make-up). GT-30: a case whose
 *                            redelivery failed again is released again - a pick of it opened before this moment picked
 *                            an earlier trip, not this one
 */
public record RedeliveryToPick(UUID caseId, UUID deliveryBatchId, Set<UUID> holdIds, Map<UUID, Integer> units,
                               UUID travelsWithBatchId, Integer travelsWithBatchSeq, boolean makeUp,
                               Instant releasedAt) {

    public RedeliveryToPick {
        holdIds = holdIds == null ? Set.of() : Set.copyOf(holdIds);
        units = units == null ? Map.of() : Map.copyOf(units);
    }

    /** With no release time: every pick naming it counts. */
    public RedeliveryToPick(UUID caseId, UUID deliveryBatchId, Set<UUID> holdIds, Map<UUID, Integer> units,
                            UUID travelsWithBatchId, Integer travelsWithBatchSeq, boolean makeUp) {
        this(caseId, deliveryBatchId, holdIds, units, travelsWithBatchId, travelsWithBatchSeq, makeUp, null);
    }

    /**
     * Whether a pick opened at {@code pickOpenedAt} picks this release of it (GT-30): opened at or after it, or no
     * time to tell by.
     */
    public static boolean pickedForRelease(Instant pickOpenedAt, Instant releasedAt) {
        return releasedAt == null || pickOpenedAt == null || !pickOpenedAt.isBefore(releasedAt);
    }

    /** Goods of a failure case delivered again (not a make-up). */
    public RedeliveryToPick(UUID caseId, UUID deliveryBatchId, Set<UUID> holdIds, Map<UUID, Integer> units,
                            UUID travelsWithBatchId, Integer travelsWithBatchSeq) {
        this(caseId, deliveryBatchId, holdIds, units, travelsWithBatchId, travelsWithBatchSeq, false);
    }

    /** A redelivery on a trip of its own. */
    public RedeliveryToPick(UUID caseId, UUID deliveryBatchId, Set<UUID> holdIds, Map<UUID, Integer> units) {
        this(caseId, deliveryBatchId, holdIds, units, null, null);
    }
}
