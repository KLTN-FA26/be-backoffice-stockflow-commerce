package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.TaxRatePeriodRequest;
import com.stockflow.order.internal.service.TaxRatePeriodService;
import com.stockflow.order.internal.service.TaxRatePeriodService.PeriodCommand;
import com.stockflow.order.internal.service.TaxRatePeriodService.PeriodView;
import com.stockflow.order.internal.service.TaxRatePeriodService.RatesView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The VAT rate periods (owner 21/12/2026): each tax class's own rate, read only, and its temporary periods - a quote
 * drawn up on a day copies the rate of that day, an e-invoice the rate of its own ({@code TaxRates.onDay}). The
 * Accountant and the administrator keep them; only a period that has not started is changed or removed. Staff only.
 */
@RestController
@RequestMapping("/api/v1/tax-rate-periods")
@Tag(name = "VAT rate periods", description = "The VAT rate of each tax class and its temporary periods")
@PermissionResource(
        code = OrderResources.TAX_RATE_PERIODS,
        group = "Accounting",
        label = "VAT rate periods",
        route = "/admin/invoicing/tax-rates",
        apiPath = "/api/v1/tax-rate-periods",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.DELETE})
class TaxRatePeriodController {

    private final TaxRatePeriodService service;

    TaxRatePeriodController(TaxRatePeriodService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "Each class's own rate, and every period by class then first day with its state (PAST, "
            + "CURRENT, UPCOMING)")
    @RequiresPermission(resource = OrderResources.TAX_RATE_PERIODS, action = Action.READ)
    public ApiResponse<RatesView> list(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(service.view());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a period starting after today. 400 TAX_RATE_PERIOD_INVALID, 409 TAX_RATE_PERIOD_OVERLAP")
    @RequiresPermission(resource = OrderResources.TAX_RATE_PERIODS, action = Action.CREATE)
    public ApiResponse<PeriodView> create(@RequestBody TaxRatePeriodRequest request,
                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(service.create(command(request), user.userId()));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Change a period that has not started. 400 TAX_RATE_PERIOD_INVALID, 404 "
            + "TAX_RATE_PERIOD_NOT_FOUND, 409 TAX_RATE_PERIOD_STARTED, TAX_RATE_PERIOD_OVERLAP")
    @RequiresPermission(resource = OrderResources.TAX_RATE_PERIODS, action = Action.UPDATE)
    public ApiResponse<PeriodView> update(@PathVariable UUID id, @RequestBody TaxRatePeriodRequest request,
                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(service.update(id, command(request)));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Remove a period that has not started. 404 TAX_RATE_PERIOD_NOT_FOUND, 409 "
            + "TAX_RATE_PERIOD_STARTED")
    @RequiresPermission(resource = OrderResources.TAX_RATE_PERIODS, action = Action.DELETE)
    public ResponseEntity<Void> delete(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        service.delete(id);
        return ResponseEntity.noContent().build();
    }

    private static PeriodCommand command(TaxRatePeriodRequest request) {
        return new PeriodCommand(request.taxClass() == null ? null : request.taxClass().strip(), request.rate(),
                request.validFrom(), request.validTo(), request.note());
    }
}
