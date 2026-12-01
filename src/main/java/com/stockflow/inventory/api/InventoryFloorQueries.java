package com.stockflow.inventory.api;

import com.stockflow.common.api.PageResponse;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What waits on the warehouse floor of one warehouse in putaway and counting, for the warehouse floor dashboard: each
 * list is its screen's own, cut to its first rows and counted. Read-only. The caller has checked that the warehouse is
 * one it may see.
 */
public interface InventoryFloorQueries {

    /**
     * A carton waiting to be put away (05): received, or released from quarantine, and not yet on a trip.
     *
     * @param receiptId          the goods receipt it came in on; null for a carton released from quarantine
     * @param units              what the carton holds
     * @param sourceLocationCode where it stands now (the receiving dock, a quarantine area)
     * @param source             RECEIPT or QUARANTINE_RELEASE, the warehouse module's names
     */
    record PutawayCard(UUID taskId, UUID receiptId, String lpn, String sku, String lotNumber, int units,
                       String sourceLocationCode, String source) {
    }

    /**
     * Someone's open putaway trip (05 §4.5), LOADING or IN_PROGRESS.
     *
     * @param nextStop the first stop with a carton still on the cart; null while LOADING or when none is left
     */
    record PutawayTripCard(UUID tripId, String status, Instant startedAt, Instant lastActivityAt, int cartons,
                           int onCart, int placed, int returned, Stop nextStop) {

        /** A stop of the trip: the bin, and the cartons still to place there. */
        public record Stop(int sequence, String locationCode, List<String> lpns) {
        }
    }

    /**
     * A cycle count assigned to someone, PLANNED or IN_PROGRESS. Never the books: a blind count shows its counter no
     * figure (20 BR-07), so no count shows one here.
     *
     * @param cartons        lines of the count, one carton each
     * @param countedCartons lines counted (found or marked not found)
     * @param recounts       lines sent back to be counted again
     */
    record CountCard(UUID countId, String countNumber, String status, String triggerType, boolean blind,
                     LocalDate plannedDate, Instant startedAt, int cartons, int countedCartons, int recounts) {
    }

    /**
     * What one person did in receiving, putaway and counting between two instants, in cartons.
     *
     * @param receivedCartons cartons made stock by the goods receipts they confirmed
     * @param returnedCartons cartons taken back in by the return receipts they confirmed
     */
    record Shift(long receivedCartons, long returnedCartons, long putAwayCartons, long countedCartons) {
    }

    /** The cartons waiting to be put away in {@code warehouseId} ({@code GET /putaway-tasks?status=PENDING}). */
    PageResponse<PutawayCard> putawayWaiting(UUID warehouseId, int limit);

    /** {@code userId}'s open putaway trip in {@code warehouseId}, if any. */
    Optional<PutawayTripCard> openTripOf(UUID userId, UUID warehouseId);

    /** The counts assigned to {@code userId} in {@code warehouseId}, open: the planned day soonest first. */
    PageResponse<CountCard> countsAssignedTo(UUID userId, UUID warehouseId, int limit);

    /** {@code userId}'s work in {@code warehouseId} from {@code from}, inclusive, to {@code to}, exclusive. */
    Shift shiftOf(UUID userId, UUID warehouseId, Instant from, Instant to);
}
