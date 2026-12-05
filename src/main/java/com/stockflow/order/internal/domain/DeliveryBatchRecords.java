package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 4B-8 (kltn-docs 17 §4.5, BR-28, BR-29): what the order module records of its delivery batches once the contract is
 * signed. The schedule itself is the contract's and never changes (14 BR-14); these are the facts of working it:
 * which batch each hold stands for, which batches were released, and how their windows were moved.
 *
 * <p>Kept beside the order aggregate, not in it: holds and window changes are written by the services that take or
 * move them, under the order's row lock, and none of them changes what the order itself is.</p>
 */
public interface DeliveryBatchRecords {

    /** A hold of the order - a SKU reservation, or an allocation after release - and the batch it stands for. */
    record Hold(UUID reservationId, UUID batchId, UUID orderLineId) {
    }

    /** A batch released to the shipping warehouse. */
    record Release(UUID batchId, int seq, UUID warehouseId, Instant releasedAt, UUID releasedBy) {
    }

    /**
     * A window moved by Sales (BR-28): exactly one of the evidence file and the chat message is set.
     */
    record WindowChange(UUID id, UUID batchId, LocalDate oldStart, LocalDate oldEnd, LocalDate newStart,
                        LocalDate newEnd, WindowChangeReason reason, String note, String evidenceFileKey,
                        String evidenceFileName, UUID evidenceMessageId, UUID changedBy, Instant changedAt) {
    }

    List<Hold> holdsOf(UUID orderId);

    /**
     * {@link #holdsOf} of several orders in one statement, by order; an order without a hold is absent. For a read of
     * many orders' schedules (role screens G-1, review T-2), whose cost must not grow with the orders.
     */
    Map<UUID, List<Hold>> holdsOfOrders(Collection<UUID> orderIds);

    /** The holds were taken for {@code batchId}'s cartons of {@code orderLineId}. */
    void recordHolds(UUID orderId, UUID batchId, UUID orderLineId, Collection<UUID> reservationIds);

    /**
     * The holds that replaced {@code replaced} (its allocations at release, a short allocation's reallocation) stand
     * for the same batch; nothing when {@code replaced} stood for none.
     */
    void carry(UUID replaced, Collection<UUID> replacements);

    /**
     * The hold no longer stands for its batch: its carton was removed from the order at the check station (08 §4.2
     * step 4), so the batch lacks it again.
     *
     * @return whether the hold stood for a batch of the order
     */
    boolean forget(UUID orderId, UUID reservationId);

    /** In schedule order. */
    List<Release> releasesOf(UUID orderId);

    /** {@link #releasesOf} of several orders in one statement, by order, each in schedule order. */
    Map<UUID, List<Release>> releasesOfOrders(Collection<UUID> orderIds);

    void recordRelease(UUID orderId, Release release);

    /**
     * A batch already released to a shipping warehouse, with when its order last changed: a row of the releasable-batches
     * list asked for every batch (WF04: "Tất cả"), which is ordered by that stamp like every list.
     */
    record ReleasedBatch(UUID orderId, UUID batchId, int seq, UUID warehouseId, Instant releasedAt,
                         Instant orderChangedAt) {
    }

    /**
     * The batches released to {@code warehouseIds} (any when null), the order changed last first, at most {@code limit}.
     * What the order was last changed at is {@code coalesce(last_modified_at, created_at)}, the sort key of every list.
     */
    List<ReleasedBatch> releasedBatches(Collection<UUID> warehouseIds, int limit);

    /** When each of these orders last changed ({@code coalesce(last_modified_at, created_at)}); an unknown one is absent. */
    Map<UUID, Instant> orderChangedAt(Collection<UUID> orderIds);

    /**
     * The batch each PARTIALLY_FULFILLED order of {@code warehouseId} (any when null) was last released for - the
     * batch its next pick task is opened for, if it has none yet (07 BR-07). One row per order; a released batch
     * is picked once its task exists, which only fulfillment knows.
     */
    List<com.stockflow.order.api.ReleasedBatchOfOrder> lastReleasePerPartiallyFulfilled(UUID warehouseId);

    /** Oldest first. */
    List<WindowChange> windowChangesOf(UUID orderId);

    /** {@link #windowChangesOf} of several orders in one statement, by order, each oldest first. */
    Map<UUID, List<WindowChange>> windowChangesOfOrders(Collection<UUID> orderIds);

    /** A delivery window: its first and last day. */
    record Window(LocalDate start, LocalDate end) {
    }

    /** A delivery batch's number in its order's schedule and its window in force, as a list shows them beside it. */
    record BatchWindow(int seq, LocalDate windowStart, LocalDate windowEnd) {
    }

    /**
     * The window of {@code batch} in force (17 BR-28): the latest move of it, or the one the contract was signed with.
     * What every reader of a batch's dates goes by - the handover's gate, the production order's default needed-by date
     * (BR-26), the coverage shown to Sales.
     */
    default Window windowInForce(UUID orderId, DeliveryBatch batch) {
        return windowInForce(windowChangesOf(orderId), batch);
    }

    /** {@link #windowInForce(UUID, DeliveryBatch)} from the order's window changes already read, oldest first. */
    static Window windowInForce(List<WindowChange> changesOfOrder, DeliveryBatch batch) {
        WindowChange latest = null;
        for (WindowChange change : changesOfOrder) {
            if (change.batchId().equals(batch.id())) {
                latest = change;
            }
        }
        return latest == null ? new Window(batch.windowStart(), batch.windowEnd())
                : new Window(latest.newStart(), latest.newEnd());
    }

    void recordWindowChange(UUID orderId, WindowChange change);
}
