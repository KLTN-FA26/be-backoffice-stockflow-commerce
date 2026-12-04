package com.stockflow.inventory.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.inventory.internal.controller.dto.BinPackingResponse;
import com.stockflow.inventory.internal.controller.dto.PutawayConfirmationRequest;
import com.stockflow.inventory.internal.controller.dto.PutawaySuggestionResponse;
import com.stockflow.inventory.internal.controller.dto.PutawayTaskResponse;
import com.stockflow.inventory.internal.controller.dto.ReturnOriginResponse;
import com.stockflow.inventory.internal.service.BinPackingService;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.inventory.internal.service.PutawayService.TaskView;
import com.stockflow.inventory.internal.service.ReturnedCartonOrigins;
import com.stockflow.warehouse.api.WarehouseView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Putaway tasks (SCRUM-92): what is waiting to go from the receiving area into bins, and where it could go. The
 * resource is the warehouse's {@code warehouse-putaway-tasks}; the tasks are served here because what is left and
 * where the goods stand are facts of the stock.
 */
@RestController
@Tag(name = "Putaway tasks", description = "Received goods waiting to be put into bins, with ranked bin suggestions")
@RequestMapping("/api/v1/putaway-tasks")
@PermissionResource(
        code = InventoryResources.PUTAWAY_TASKS,
        group = "Warehouse",
        label = "Putaway tasks",
        route = "/warehouse/putaway-tasks",
        apiPath = "/api/v1/putaway-tasks",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
class PutawayController {

    private final PutawayService putaway;
    private final ResponseLabels labels;
    private final ReturnedCartonOrigins origins;
    private final BinPackingService binPackings;
    private final StockPackageWebMapper packingMapper;

    PutawayController(PutawayService putaway, ResponseLabels labels, ReturnedCartonOrigins origins,
                      BinPackingService binPackings, StockPackageWebMapper packingMapper) {
        this.binPackings = binPackings;
        this.packingMapper = packingMapper;
        this.putaway = putaway;
        this.labels = labels;
        this.origins = origins;
    }

    @GetMapping
    @Operation(summary = "Putaway tasks of a receipt, or the open ones of a warehouse",
            description = "Give receiptId (every task of the receipt) or warehouseId (the PENDING and IN_PROGRESS "
                    + "tasks whose goods stand in it); neither is 400 VALIDATION_FAILED. No suggestions here.")
    @RequiresPermission(resource = InventoryResources.PUTAWAY_TASKS, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PageResponse<PutawayTaskResponse>> list(
            @RequestParam(required = false) UUID warehouseId,
            @RequestParam(required = false) UUID receiptId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        PageResponse<TaskView> tasks = putaway.list(warehouseId, receiptId, status, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size);
        Map<UUID, WarehouseView> warehouses = labels.warehouses(tasks.items().stream().map(TaskView::warehouseId));
        // WF-05 (05 §4.4): a carton released from quarantine names the return it came back on, and its order.
        Map<UUID, ReturnedCartonOrigins.Origin> originOf = origins.ofTasks(tasks.items());
        return ApiResponse.ok(tasks.map(task -> toResponse(task, warehouses, originOf.get(task.id()))));
    }

    @GetMapping("/{taskId}")
    @Operation(summary = "One putaway task: what is left, where it stands and up to 10 ranked bins")
    @RequiresPermission(resource = InventoryResources.PUTAWAY_TASKS, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<PutawayTaskResponse> get(@PathVariable UUID taskId) {
        return ApiResponse.ok(toResponse(putaway.get(taskId), labels, origins));
    }

    @GetMapping("/{taskId}/suggestions/{locationCode}/packing")
    @Operation(summary = "How a bin would stand with the task's carton in it (trial packing, to draw in 3D)",
            description = "Any bin of the task's warehouse, suggested or not: what stands there (the task's carton "
                    + "left out), the places other putaway trips hold, and the task's carton (kind INCOMING), arranged "
                    + "as putaway judges room - the same reads the suggestions are ranked with. refusal is the "
                    + "ranking's verdict: DOES_NOT_FIT, NO_ROOM (room or load) or null. 404 PUTAWAY_TASK_NOT_FOUND, "
                    + "LOCATION_NOT_FOUND; 422 PUTAWAY_TARGET_NOT_BIN for an area; 409 MOVE_ACROSS_WAREHOUSES.")
    @RequiresPermission(resource = InventoryResources.PUTAWAY_TASKS, action = Action.READ, scope = DataScope.WAREHOUSE)
    public ApiResponse<BinPackingResponse> packing(@PathVariable UUID taskId, @PathVariable String locationCode) {
        return ApiResponse.ok(packingMapper.toResponse(binPackings.ofTask(taskId, locationCode)));
    }

    @PostMapping("/{taskId}/confirmations")
    @Operation(summary = "Put a task's goods into a bin, by scan",
            description = "Takes {locationCode, lpn}: the task's carton goes into the bin whole. Answers the task as "
                    + "it now stands. Refused: DONE task 409, other carton 409, an area that is not OVERFLOW 422, "
                    + "another warehouse's, unusable or full 409, a carton that does not fit the bin 422 "
                    + "CARTON_DOES_NOT_FIT_BIN. An OVERFLOW area of the warehouse is taken only when no bin takes "
                    + "the carton (05 BR-13); otherwise 409 PUTAWAY_OVERFLOW_NOT_ALLOWED.")
    @RequiresPermission(resource = InventoryResources.PUTAWAY_TASKS, action = Action.UPDATE, scope = DataScope.WAREHOUSE)
    public ApiResponse<PutawayTaskResponse> confirm(@PathVariable UUID taskId,
                                                    @Valid @RequestBody PutawayConfirmationRequest request,
                                                    @AuthenticatedUser CurrentUser actor) {
        return ApiResponse.ok(toResponse(putaway.confirm(taskId, request.locationCode(), request.lpn(),
                actor.userId()), labels, origins));
    }

    /** Package-private: a quarantine release answers the task it opened in the same shape. */
    static PutawayTaskResponse toResponse(TaskView task, ResponseLabels labels, ReturnedCartonOrigins origins) {
        return toResponse(task, labels.warehouses(Stream.of(task.warehouseId())),
                origins.ofTasks(java.util.List.of(task)).get(task.id()));
    }

    /** Package-private: the quarantine's list of returns names where its cartons came from in the same shape. */
    static ReturnOriginResponse toResponse(ReturnedCartonOrigins.Origin origin) {
        return origin == null ? null : new ReturnOriginResponse(origin.returnReceiptId(), origin.returnReceiptNumber(),
                origin.orderId(), origin.orderNumber(), origin.shipmentId(), origin.shipmentCode(),
                origin.returnRequestId(), origin.rmaNumber(), origin.deliveryFailureCaseId(),
                origin.deliveryFailureCaseStatus(), origin.receivedAt());
    }

    private static PutawayTaskResponse toResponse(TaskView task, Map<UUID, WarehouseView> warehouses,
                                                  ReturnedCartonOrigins.Origin origin) {
        return new PutawayTaskResponse(task.id(), task.goodsReceiptId(), task.goodsReceiptLineId(), task.sku(),
                task.lotNumber(), task.quantity(), task.left(), task.sourceLocationCode(), task.warehouseId(),
                task.lpn(), task.status(), task.targetLocationCode(), task.suggestions().stream()
                .map(s -> new PutawaySuggestionResponse(s.locationCode(), s.reason().name(), s.freeVolumeM3(),
                        s.freeWeightKg())).toList(), task.overflowLocationCodes(), task.source().name(),
                ResponseLabels.code(warehouses, task.warehouseId()),
                ResponseLabels.warehouseName(warehouses, task.warehouseId()), toResponse(origin));
    }
}
