package com.stockflow.fulfillment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * A picked order waiting at the check station (kltn-docs 08 §4.1 step 1).
 *
 * @param status       the check session: {@code PENDING}, {@code IN_PROGRESS} or, when the queue was asked for every check, {@code COMPLETED}
 * @param startedBy    who started the check; null while PENDING
 * @param cartonCount  the session's cartons, not removed (none before it starts)
 * @param checkedCount of them, scanned
 * @param labeledCount of them, labelled
 * @param taskNumber   the task's human number {@code PK-yyyyMMdd-nnnn}, shown instead of its UUID
 * @param warehouseCode the code (prefix) of {@code warehouseId}, so the queue needs no warehouse list; null only if
 *                     the warehouse is unknown
 * @param warehouseName the name of {@code warehouseId}; null only if the warehouse is unknown
 * @param holdReason    why the order is on hold; absent when it is not. A held order stays in the queue (shown dimmed):
 *                      only labelling and completing are refused until Sales resolves the hold (WF4-K2)
 */
public record CartonCheckQueueRowResponse(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId,
                                          String status, Instant pickedAt, String pickerName, UUID startedBy,
                                          String startedByName, Instant startedAt, int cartonCount, int checkedCount,
                                          int labeledCount, int shipmentCount, String taskNumber,
                                          String warehouseCode, String warehouseName,
                                          @JsonInclude(JsonInclude.Include.NON_NULL) String holdReason) {
}
