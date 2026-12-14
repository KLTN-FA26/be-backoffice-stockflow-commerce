package com.stockflow.fulfillment.api;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What waits on the warehouse floor of one warehouse in picking, the check station and dispatch, for the warehouse
 * floor dashboard: each list is the screen's own (the same queue, the same order), cut to its first rows and counted.
 * Read-only. The caller has checked that the warehouse is one it may see; the reads that the screens limit by the
 * caller's warehouses do so here too, under the scope in force.
 */
public interface FulfillmentFloorQueries {

    /**
     * A pick task assigned to someone, open (PENDING or PICKING), with how far it has got and when it is due.
     *
     * @param cartons       the task's live lines: one line is one whole carton (07 BR-04)
     * @param pickedCartons lines scanned (PICKED or STAGED)
     * @param shortCartons  lines reported short
     * @param openCartons   lines still to scan
     * @param batchSeq      the delivery batch it picks, from 1; null for an order released whole
     * @param windowStart   that batch's delivery window in force; null without a batch
     * @param windowEnd     its last day: from the day after the batch is late; null without a batch
     * @param orderStatus   the order's status now (ON_HOLD: picking is refused until the hold is resolved)
     * @param holdReason    why the order is held; null when it is not
     */
    record PickTaskCard(UUID taskId, String taskNumber, UUID orderId, String orderNumber, String status,
                        PickDestination destination, String stagingLocationCode, Instant assignedAt,
                        Instant startedAt, int cartons, int pickedCartons, int shortCartons, int openCartons,
                        Integer batchSeq, LocalDate windowStart, LocalDate windowEnd, String orderStatus,
                        String holdReason) {
    }

    /**
     * An order at the check station (08 §4.1): picked, its carton check PENDING or IN_PROGRESS.
     *
     * @param startedBy  who began the check, the only one who may go on with it; null while PENDING
     * @param holdReason why the order is held; null when it is not (a held order is shown, never hidden)
     */
    record PackingCard(UUID taskId, String taskNumber, UUID orderId, String orderNumber, String status,
                       Instant pickedAt, String pickerName, UUID startedBy, String startedByName, Instant startedAt,
                       int cartons, int checkedCartons, int labeledCartons, String holdReason) {
    }

    /**
     * A picked carton that has to go back (07 §4.5): its task was cancelled, or the check station removed it.
     *
     * @param toQuarantine          removed as damaged: it goes to a quarantine area, not a bin
     * @param overflowLocationCodes the warehouse's OVERFLOW areas when no bin takes it; empty while one does
     */
    record PutBackCard(UUID taskId, String taskNumber, String orderNumber, UUID pickLineId, String sku,
                       String lotNumber, String lpn, String fromLocationCode, Instant pickedAt, boolean toQuarantine,
                       List<String> overflowLocationCodes) {
    }

    /**
     * A trip still to be handed over: PLANNED, ASSIGNED, or LOADING / VEHICLE_BOOKED of before. {@code code} is the trip
     * code (09 BR-24); {@code vehiclePlate} and {@code driverName} the assigned vehicle and driver as copied onto it;
     * {@code waybillNo} history - the waybill number of a vehicle booked before XR-2, null on a trip assigned.
     */
    record LoadCard(UUID loadId, String code, String status, String vehiclePlate,
                    String driverName, int shipments, int cartons, Instant loadingStartedAt, UUID loadPlanId,
                    String loadPlanCode, Integer vehicleSeq, String waybillNo) {
    }

    /** What one person did in picking and at the check station between two instants, in cartons. */
    record Shift(long pickedCartons, long checkedCartons, long labeledCartons, long putBackCartons) {
    }

    /** {@code userId}'s open pick tasks in {@code warehouseId}: PICKING first, then the batch due soonest. */
    PageResponse<PickTaskCard> pickTasksOf(UUID userId, UUID warehouseId, int limit);

    /** The check {@code user} has started and not completed in {@code warehouseId}, if any. */
    Optional<PackingCard> packingSessionOf(CurrentUser user, UUID warehouseId);

    /** The check station's queue ({@code GET /fulfillment/packing-queue}), oldest pick first. */
    PageResponse<PackingCard> packingQueue(CurrentUser user, UUID warehouseId, int limit);

    /** The cartons waiting to be put back ({@code GET /fulfillment/put-backs}), in the screen's order. */
    PageResponse<PutBackCard> putBacks(CurrentUser user, UUID warehouseId, int limit);

    /** The trips still to hand over: LOADING first, then ASSIGNED, then VEHICLE_BOOKED (of before), then PLANNED. */
    PageResponse<LoadCard> loadsToLoad(UUID warehouseId, int limit);

    /** {@code userId}'s work in {@code warehouseId} from {@code from}, inclusive, to {@code to}, exclusive. */
    Shift shiftOf(UUID userId, UUID warehouseId, Instant from, Instant to);
}
