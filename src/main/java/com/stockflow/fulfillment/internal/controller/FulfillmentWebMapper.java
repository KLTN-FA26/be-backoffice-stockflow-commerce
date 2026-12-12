package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.api.FulfillmentAssignee;
import com.stockflow.fulfillment.api.FulfillmentTask;
import com.stockflow.fulfillment.internal.controller.dto.AssigneeResponse;
import com.stockflow.fulfillment.internal.controller.dto.FulfillmentTaskResponse;
import com.stockflow.fulfillment.internal.controller.dto.PickLineResponse;
import com.stockflow.fulfillment.internal.controller.dto.PutBackRowResponse;
import com.stockflow.fulfillment.internal.service.PickLists;
import org.springframework.stereotype.Component;

@Component
class FulfillmentWebMapper {
    FulfillmentTaskResponse toResponse(FulfillmentTask task) {
        return new FulfillmentTaskResponse(task.taskId(), task.orderId(), task.orderNumber(), task.warehouseId(),
                task.assignedUserId(), task.assignedUserName(), task.pickStatus(), task.packStatus(),
                task.assignedAt(), task.startedAt(), task.pickedAt(), task.packedAt(),
                task.lines() == null ? null : task.lines().stream()
                        .map(l -> new FulfillmentTaskResponse.TaskLine(l.lineId(), l.sku(), l.quantity(),
                                l.designSnapshotId(), l.printLine()))
                        .toList(),
                task.paymentDue() == null ? null : new FulfillmentTaskResponse.PaymentDue(
                        task.paymentDue().amountDueBeforeHandover(), task.paymentDue().currency()),
                task.shipmentId(), task.destination().name(), task.stagingLocationCode(), task.stagedAt(),
                task.movedToDispatchAt(), task.topUpAvailable(), task.taskNumber(), task.warehouseCode(),
                task.warehouseName(), task.redeliveryCaseId(), task.travelsWithBatchSeq(), task.makeUpCardId());
    }

    AssigneeResponse toResponse(FulfillmentAssignee assignee) {
        return new AssigneeResponse(assignee.userId(), assignee.displayName(), assignee.roles());
    }

    com.stockflow.fulfillment.internal.controller.dto.PickRouteStopResponse toResponse(PickLists.PickRouteStop stop) {
        return new com.stockflow.fulfillment.internal.controller.dto.PickRouteStopResponse(stop.sequence(),
                stop.locationCode(), stop.x(), stop.y(), stop.path() == null ? null : stop.path().stream()
                        .map(p -> new com.stockflow.fulfillment.internal.controller.dto.PickRouteStopResponse.Point(
                                p.x(), p.y())).toList(), stop.lineIds());
    }

    PickLineResponse toResponse(PickLists.PickLineView line) {
        return new PickLineResponse(line.lineId(), line.taskId(), line.sequenceNo(), line.orderLineId(), line.sku(),
                line.barcode(), line.locationCode(), line.lotNumber(), line.allocatedQty(), line.pickedQty(),
                line.status(), line.pickedAt(), line.putBackQty(), line.putBackLocationCode(), line.putBackAt(),
                line.shortQty(), line.shortReason() == null ? null : line.shortReason().name(), line.lpn(),
                line.wholeCarton(), line.stagedAt(), line.stagedLocationCode(), line.removalReason(),
                line.replacementPending());
    }

    PutBackRowResponse toResponse(PickLists.PutBackRow row) {
        return new PutBackRowResponse(row.taskId(), row.orderNumber(), row.warehouseId(), row.lineId(), row.sku(),
                row.lotNumber(), row.lpn(), row.pickedQty(), row.fromLocationCode(), row.pickedAt(),
                row.quarantine(), row.overflowLocationCodes(), row.taskNumber(), row.warehouseCode(),
                row.warehouseName());
    }
}
