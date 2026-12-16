package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.CostSheetRequests;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.domain.MarginLayer;
import com.stockflow.order.internal.service.CostSheetService;
import com.stockflow.order.internal.service.CostSheetShortcuts;
import com.stockflow.order.internal.service.CostSheetService.CostSheetFilter;
import com.stockflow.order.internal.service.CostSheetService.EnterCostSheetCommand;
import com.stockflow.order.internal.service.CostSheetService.SheetView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The cost sheets (ADR-0021; THIET-KE k.1): a customer SKU's unit cost by carton break, with the price band of each
 * break worked out when it is read. Read by the Sales Manager, the Accountant, the Production Coordinator and the
 * administrator; entered by the Accountant. Sales Staff hold no grant on it: a floor and its percent give the cost away,
 * so every handler that shows a cost is behind {@code sales-cost-sheets}. Staff only.
 */
@RestController
@Tag(name = "Cost sheets", description = "Unit costs of customers' SKUs by carton break and their price bands")
@PermissionResource(
        code = OrderResources.COST_SHEETS,
        group = "Sales",
        label = "Cost sheets and price bands",
        route = "/admin/cost-sheets",
        apiPath = "/api/v1/cost-sheets",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE})
class CostSheetController {

    private static final SortWhitelist SORT = SortWhitelist.of("sku", "validUntil", "enteredAt")
            .withDefaultUpdated();

    private final CostSheetService costSheets;
    private final CostSheetShortcuts shortcuts;

    CostSheetController(CostSheetService costSheets, CostSheetShortcuts shortcuts) {
        this.costSheets = costSheets;
        this.shortcuts = shortcuts;
    }

    /** "Gia hạn giá vốn": the version of the sheet the Accountant extends. */
    @Schema(name = "CostSheetExtensionRequest")
    record ExtensionRequest(@NotNull(message = "version is required") Long version) {
    }

    @GetMapping("/api/v1/cost-sheets")
    @Operation(summary = "The sheets in force, one per SKU, with each break's band (\"Giá vốn & khung giá\"). state "
            + "VALID | EXPIRED; expiringWithinDays: still valid and ending within that many days; layer: where the "
            + "band comes from (DEFAULT, PRODUCT_TYPE, SKU)")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<PageResponse<SheetView>> list(
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) UUID printProductTypeId,
            @RequestParam(required = false) CostSheetService.State state,
            @RequestParam(required = false) Integer expiringWithinDays,
            @RequestParam(required = false) Boolean hasOwnBand,
            @RequestParam(required = false) MarginLayer layer,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        CostSheetFilter filter = new CostSheetFilter(customerId, sku, printProductTypeId, state,
                expiringWithinDays == null ? null : Math.max(0, expiringWithinDays), hasOwnBand, layer);
        return ApiResponse.ok(Pages.toResponse(costSheets.list(filter, Pages.of(page, size, SORT.parse(sort)))));
    }

    @GetMapping("/api/v1/cost-sheets/expiring")
    @Operation(summary = "The sheets in force ending within withinDays days (default: the policy's notice days), the "
            + "SKUs in use first - the Accountant's reminder list (T1)")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<List<CostSheetShortcuts.ExpiringView>> expiring(
            @RequestParam(required = false) Integer withinDays, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(shortcuts.expiring(withinDays));
    }

    @PostMapping("/api/v1/cost-sheets/{id}/extension")
    @Operation(summary = "\"Gia hạn giá vốn\" (T1b): a new sheet of the same SKU with the same breaks and costs, valid "
            + "from today for the policy's default days, never ending before the old one, origin EXTENDED; the old one "
            + "is superseded and its SKU band goes with it. 404 COST_SHEET_NOT_FOUND; 409 COST_SHEET_SUPERSEDED, "
            + "OPTIMISTIC_LOCK, COST_SHEET_SKU_INACTIVE, COST_SHEET_EXTENSION_NOT_LATER")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.CREATE)
    public ApiResponse<SheetView> extend(@PathVariable UUID id, @Valid @RequestBody ExtensionRequest request,
                                         @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costSheets.extend(id, request.version(), user.userId()));
    }

    @GetMapping("/api/v1/customer-skus/{sku}/cost-copy-candidates")
    @Operation(summary = "\"Chép từ mã khác\" (T3): the sheets of the SKUs drawn on the same variant and of the SKU "
            + "it revises, to fill the form with - nothing is saved. 404 CUSTOMER_SKU_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<List<CostSheetShortcuts.CopyCandidate>> copyCandidates(@PathVariable String sku,
                                                                               @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(shortcuts.copyCandidates(sku));
    }

    @GetMapping("/api/v1/cost-requests/by-quote-request/{quoteRequestId}")
    @Operation(summary = "Every SKU a quote request waits a cost for (T3b), each with its pricing request, its newest "
            + "sheet and that of the SKU it revises; each SKU is saved by its own POST /cost-sheets. 404 NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<List<CostSheetShortcuts.QuoteRequestEntry>> byQuoteRequest(@PathVariable UUID quoteRequestId,
                                                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(shortcuts.byQuoteRequest(quoteRequestId));
    }

    @GetMapping("/api/v1/cost-sheets/{id}")
    @Operation(summary = "One sheet with its bands and its history (costs and band). 404 COST_SHEET_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<SheetView> get(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costSheets.get(id));
    }

    @GetMapping("/api/v1/customer-skus/{sku}/cost-sheets")
    @Operation(summary = "Every sheet of a SKU, newest first, each with its origin and source. 404 "
            + "CUSTOMER_SKU_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.READ)
    public ApiResponse<List<SheetView>> ofSku(@PathVariable String sku, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(costSheets.ofSku(sku));
    }

    @PostMapping("/api/v1/cost-sheets")
    @Operation(summary = "Enter a new sheet for a customer SKU; it supersedes the one in force and its band follows the "
            + "policy at once. 400 COST_SHEET_BREAKS_INVALID, COST_SHEET_VALIDITY_INVALID; 404 CUSTOMER_SKU_NOT_FOUND, "
            + "COST_SHEET_NOT_FOUND (source); 409 COST_SHEET_SKU_INACTIVE")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.CREATE)
    public ApiResponse<SheetView> enter(@Valid @RequestBody CostSheetRequests.Enter request,
                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        List<CostBreak> breaks = request.breaks().stream()
                .map(b -> new CostBreak(b.minCartons() == null ? 0 : b.minCartons(), b.unitCost()))
                .toList();
        return ApiResponse.ok(costSheets.enter(new EnterCostSheetCommand(request.sku(), request.validFrom(),
                request.validUntil(), breaks, request.sourceSheetId(), request.note()), user.userId()));
    }
}
