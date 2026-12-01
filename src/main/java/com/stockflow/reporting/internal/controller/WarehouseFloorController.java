package com.stockflow.reporting.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.reporting.internal.service.WarehouseFloor;
import com.stockflow.reporting.internal.service.WarehouseFloorService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The warehouse floor dashboard ({@link WarehouseFloorService}): the first screen of the Warehouse Staff, and of a
 * warehouse manager working the floor. {@code reporting-warehouse-floor:READ}, scope WAREHOUSE: only a warehouse the
 * caller is assigned to.
 */
@RestController
@RequestMapping("/api/v1/reports/warehouse-floor")
@Tag(name = "Warehouse floor dashboard", description = "One person's work in one warehouse, now: their own tasks, "
        + "the warehouse's shared queues, what is about to arrive, and what they did today")
@PermissionResource(
        code = ReportingResources.WAREHOUSE_FLOOR,
        group = "Reports",
        label = "Warehouse floor dashboard",
        route = "/warehouse/floor",
        apiPath = "/api/v1/reports/warehouse-floor",
        actions = {Action.VIEW_PAGE, Action.READ})
class WarehouseFloorController {

    private final WarehouseFloorService floor;

    WarehouseFloorController(WarehouseFloorService floor) {
        this.floor = floor;
    }

    @GetMapping
    @Operation(summary = "The caller's warehouse floor dashboard in one warehouse",
            description = "Needs reporting-warehouse-floor:READ; 403 OUT_OF_DATA_SCOPE for a warehouse the caller is "
                    + "not assigned to, 404 WAREHOUSE_NOT_FOUND for an unknown or inactive one. A section is null when "
                    + "the caller may not work it (needs its screen's READ and its step's UPDATE), and its key is in "
                    + "failedSections when it could not be read. 'my' sections are the caller's own; the others are "
                    + "the warehouse's. Days are Asia/Ho_Chi_Minh. Poll at most once a minute.")
    @RequiresPermission(resource = ReportingResources.WAREHOUSE_FLOOR, action = Action.READ,
            scope = DataScope.WAREHOUSE)
    public ApiResponse<WarehouseFloor> floor(
            @AuthenticatedUser CurrentUser user,
            @Parameter(description = "The warehouse the caller works in now") @RequestParam UUID warehouseId,
            @Parameter(description = "Items a shared queue lists, 1..20; default 5. The caller's own tasks and "
                    + "counts are listed up to 20 whatever this is")
            @RequestParam(defaultValue = "" + WarehouseFloorService.DEFAULT_ROWS) int rows) {
        return ApiResponse.ok(floor.of(user, warehouseId, rows));
    }
}
