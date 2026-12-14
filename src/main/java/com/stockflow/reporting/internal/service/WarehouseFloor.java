package com.stockflow.reporting.internal.service;

import com.stockflow.fulfillment.api.FulfillmentFloorQueries;
import com.stockflow.inventory.api.InventoryFloorQueries;
import com.stockflow.procurement.api.GoodsReceiptSummary;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The warehouse floor dashboard of one person in one warehouse ({@link WarehouseFloorService}): their own work, the
 * warehouse's shared queues, what is about to arrive, and what they have done today. A section is null when the
 * caller may not work it (the screen it counts is not theirs), and listed in {@code failedSections} when it could not
 * be read; the others are shown either way.
 */
@Schema(description = "The warehouse floor dashboard: one person's work in one warehouse, now")
public record WarehouseFloor(
        @Schema(description = "When it was read") Instant generatedAt,
        @Schema(description = "Today in Asia/Ho_Chi_Minh: the day 'due', 'late' and the shift are read on")
        LocalDate businessDate,
        Warehouse warehouse,
        @Schema(description = "My open pick tasks: PICKING first, then the delivery batch due soonest")
        Section<FulfillmentFloorQueries.PickTaskCard> myPickTasks,
        @Schema(description = "My open putaway trip; null when I have none") InventoryFloorQueries.PutawayTripCard
        myPutawayTrip,
        @Schema(description = "The carton check I started and have not completed; null when none")
        FulfillmentFloorQueries.PackingCard myPackingSession,
        @Schema(description = "Cycle counts assigned to me, open: in progress first, then by planned day")
        Section<InventoryFloorQueries.CountCard> myCycleCounts,
        @Schema(description = "Cartons waiting to be put away (status PENDING)")
        Section<InventoryFloorQueries.PutawayCard> putawayWaiting,
        @Schema(description = "Orders at the check station, oldest pick first")
        Section<FulfillmentFloorQueries.PackingCard> packingQueue,
        @Schema(description = "Picked cartons to put back to a bin or quarantine")
        Section<FulfillmentFloorQueries.PutBackCard> putBacks,
        @Schema(description = "Goods and return receipts still DRAFT: being counted")
        Section<GoodsReceiptSummary> receiptsInProgress,
        @Schema(description = "Trips to hand over: LOADING (of before), then ASSIGNED, then VEHICLE_BOOKED (of before), then PLANNED")
        Section<FulfillmentFloorQueries.LoadCard> loadsToLoad,
        @Schema(description = "Production orders due to arrive at this warehouse within two days, or late")
        Section<IncomingProduction> incomingProduction,
        @Schema(description = "What I did in this warehouse today; null when it could not be read") Shift myShift,
        @Schema(description = "Keys of the sections that could not be read; the rest is shown")
        List<String> failedSections) {

    public WarehouseFloor {
        failedSections = List.copyOf(failedSections);
    }

    @Schema(description = "The warehouse the dashboard is of")
    public record Warehouse(UUID id, String code, String name) {
    }

    /**
     * One queue.
     *
     * @param count    every item waiting, not only those listed
     * @param severity INFO: nothing waits or it is informational; WARN: someone has to act; CRITICAL: an item has
     *                 crossed its line (due today or late)
     * @param urgent   items among those listed that made it CRITICAL
     * @param items    the first ones, in the queue's order
     */
    public record Section<T>(long count,
                             @Schema(allowableValues = {"INFO", "WARN", "CRITICAL"}) String severity,
                             int urgent, List<T> items) {
        public Section {
            items = List.copyOf(items);
        }
    }

    /**
     * A production order on its way to this warehouse.
     *
     * @param reason          LATE (past its need-by day), PRODUCER_OVERDUE (past the producer's day), AT_RISK,
     *                        DUE_SOON: the follow-up rules of the production order screens
     * @param daysLate        days past the day it was due; null when not late
     * @param cartons         cartons ordered
     * @param receivedCartons cartons received so far on confirmed receipts
     */
    public record IncomingProduction(UUID productionOrderId, String code, String status, String salesOrderNumber,
                                     Integer deliveryBatchSeq, LocalDate needByDate, LocalDate expectedCompletionDate,
                                     String reason, Integer daysLate, int cartons, int receivedCartons,
                                     List<Line> lines) {
        public record Line(String sku, int cartons, int unitsPerCarton, int receivedCartons) {
        }
    }

    /** What I did in this warehouse today, in cartons. */
    public record Shift(long received, long returned, long putAway, long picked, long checked, long labeled,
                        long putBack, long counted) {
    }
}
