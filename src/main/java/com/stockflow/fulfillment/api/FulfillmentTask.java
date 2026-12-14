package com.stockflow.fulfillment.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Task-scoped fulfillment view; it deliberately exposes no design storage key.
 *
 * @param orderNumber      the number the order is known by, so a pick list needs no call to the orders API
 * @param warehouseId      the warehouse the goods are picked in (BR-SEC-002)
 * @param assignedUserName display name of the assignee; null while nobody is assigned
 * @param lines            what to pick, set only when one task is read by id; null on list rows
 * @param paymentDue       set on the answer to completing the package when the order still owes money that must be
 *                         paid before its goods leave (G3-Q4, G2-3): the early warning - the handover will be refused
 *                         until it is paid; null otherwise
 * @param shipmentId       set on the answer to completing packing: the shipment the sealed packages now make up
 *                         (READY_TO_DISPATCH, G4-5); null otherwise
 * @param destination      where the cartons go (kltn-docs 07 §1): {@code DISPATCH} or {@code STAGING}
 * @param stagingLocationCode the staging area of a {@code STAGING} task; null for a {@code DISPATCH} one
 * @param stagedAt         when every carton of a {@code STAGING} task was last in its staging area; null until then
 * @param movedToDispatchAt when the warehouse manager moved the staged task to dispatch, deducting its cartons (07
 *                         §4.3 step 8); null until then
 * @param topUpAvailable   set only when one task is read by id: the task is STAGED or PICKED, its check not complete,
 *                         and the order holds cartons for it that no line takes yet - what a top-up adds (07 §4.3 step
 *                         7); null on list rows and write answers
 * @param taskNumber       the task's human number {@code PK-yyyyMMdd-nnnn}, what people read and search by instead of
 *                         its UUID
 * @param warehouseCode    the code (prefix) of {@code warehouseId}, so a screen names the warehouse without the
 *                         warehouse list or {@code warehouse-warehouses:READ}; null only if the warehouse is unknown
 * @param warehouseName    the name of {@code warehouseId}; null only if the warehouse is unknown
 * @param redeliveryCaseId the delivery failure case whose returned goods the task picks again (WF-05 redelivery spec
 *                         §3.1.4): a second pick of a batch picked once already; null for an ordinary task
 * @param travelsWithBatchSeq a redelivery riding with the order's next batch: that batch's seq - the two tasks go on
 *                         one vehicle; null otherwise. P7c: for a make-up, the batch it was released with
 * @param makeUpCardId     P7c: the "Giao thiếu N thùng" card whose make-up delivery the task picks - a second pick of
 *                         the card's batch (17 §4.16 step 74); null otherwise
 */
public record FulfillmentTask(
        UUID taskId,
        UUID orderId,
        String orderNumber,
        UUID warehouseId,
        UUID assignedUserId,
        String assignedUserName,
        String pickStatus,
        String packStatus,
        Instant assignedAt,
        Instant startedAt,
        Instant pickedAt,
        Instant packedAt,
        List<Line> lines,
        PaymentDue paymentDue,
        UUID shipmentId,
        PickDestination destination,
        String stagingLocationCode,
        Instant stagedAt,
        Instant movedToDispatchAt,
        Boolean topUpAvailable,
        String taskNumber,
        String warehouseCode,
        String warehouseName,
        UUID redeliveryCaseId,
        Integer travelsWithBatchSeq,
        UUID makeUpCardId
) {
    public FulfillmentTask {
        lines = lines == null ? null : List.copyOf(lines);
        destination = destination == null ? PickDestination.DISPATCH : destination;
    }

    /** A task that picks no make-up delivery. */
    public FulfillmentTask(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, UUID assignedUserId,
                           String assignedUserName, String pickStatus, String packStatus, Instant assignedAt,
                           Instant startedAt, Instant pickedAt, Instant packedAt, List<Line> lines,
                           PaymentDue paymentDue, UUID shipmentId, PickDestination destination,
                           String stagingLocationCode, Instant stagedAt, Instant movedToDispatchAt,
                           Boolean topUpAvailable, String taskNumber, String warehouseCode, String warehouseName,
                           UUID redeliveryCaseId, Integer travelsWithBatchSeq) {
        this(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName, pickStatus, packStatus,
                assignedAt, startedAt, pickedAt, packedAt, lines, paymentDue, shipmentId, destination,
                stagingLocationCode, stagedAt, movedToDispatchAt, topUpAvailable, taskNumber, warehouseCode,
                warehouseName, redeliveryCaseId, travelsWithBatchSeq, null);
    }

    /** A task picked to dispatch, as written before team plan 4C-5 gave tasks a destination. */
    public FulfillmentTask(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, UUID assignedUserId,
                           String assignedUserName, String pickStatus, String packStatus, Instant assignedAt,
                           Instant startedAt, Instant pickedAt, Instant packedAt, List<Line> lines,
                           PaymentDue paymentDue, UUID shipmentId) {
        this(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName, pickStatus, packStatus,
                assignedAt, startedAt, pickedAt, packedAt, lines, paymentDue, shipmentId, PickDestination.DISPATCH,
                null, null, null, null, null, null, null, null, null);
    }

    /** A task as written before a top-up was offered on it (07 §4.3 step 7): not said. */
    public FulfillmentTask(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, UUID assignedUserId,
                           String assignedUserName, String pickStatus, String packStatus, Instant assignedAt,
                           Instant startedAt, Instant pickedAt, Instant packedAt, List<Line> lines,
                           PaymentDue paymentDue, UUID shipmentId, PickDestination destination,
                           String stagingLocationCode, Instant stagedAt, Instant movedToDispatchAt) {
        this(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName, pickStatus, packStatus,
                assignedAt, startedAt, pickedAt, packedAt, lines, paymentDue, shipmentId, destination,
                stagingLocationCode, stagedAt, movedToDispatchAt, null, null, null, null, null, null);
    }

    public FulfillmentTask(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, UUID assignedUserId,
                           String assignedUserName, String pickStatus, String packStatus, Instant assignedAt,
                           Instant startedAt, Instant pickedAt, Instant packedAt, List<Line> lines) {
        this(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName, pickStatus, packStatus,
                assignedAt, startedAt, pickedAt, packedAt, lines, null, null);
    }

    public FulfillmentTask withPaymentDue(PaymentDue due) {
        return new FulfillmentTask(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName,
                pickStatus, packStatus, assignedAt, startedAt, pickedAt, packedAt, lines, due, shipmentId,
                destination, stagingLocationCode, stagedAt, movedToDispatchAt, topUpAvailable, taskNumber,
                warehouseCode, warehouseName, redeliveryCaseId, travelsWithBatchSeq, makeUpCardId);
    }

    public FulfillmentTask withShipment(UUID shipment) {
        return new FulfillmentTask(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName,
                pickStatus, packStatus, assignedAt, startedAt, pickedAt, packedAt, lines, paymentDue, shipment,
                destination, stagingLocationCode, stagedAt, movedToDispatchAt, topUpAvailable, taskNumber,
                warehouseCode, warehouseName, redeliveryCaseId, travelsWithBatchSeq, makeUpCardId);
    }

    /** The same task saying whether a top-up would add lines to it (07 §4.3 step 7). */
    public FulfillmentTask withTopUpAvailable(boolean available) {
        return new FulfillmentTask(taskId, orderId, orderNumber, warehouseId, assignedUserId, assignedUserName,
                pickStatus, packStatus, assignedAt, startedAt, pickedAt, packedAt, lines, paymentDue, shipmentId,
                destination, stagingLocationCode, stagedAt, movedToDispatchAt, available, taskNumber, warehouseCode,
                warehouseName, redeliveryCaseId, travelsWithBatchSeq, makeUpCardId);
    }

    /** Money the order must receive before its goods may be handed to the carrier. */
    public record PaymentDue(java.math.BigDecimal amountDueBeforeHandover, String currency) { }

    /** One order line to pick (docs 07 Input: order number and lines with SKU and quantity). */
    public record Line(UUID lineId, String sku, int quantity, UUID designSnapshotId, boolean printLine) { }
}
