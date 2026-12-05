package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.payment.internal.service.HandoverGrantService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Uses Sales' existing contract-edit permission and accounting's installment-read permission. */
@RestController
class HandoverGrantController {
    public record GrantRequest(@NotBlank @Size(max = 500) String reason) { }
    private final HandoverGrantService grants;
    HandoverGrantController(HandoverGrantService grants) { this.grants = grants; }

    @PostMapping("/api/v1/orders/{orderId}/delivery-batches/{batchId}/handover-grants")
    @Operation(summary = "Sales grants deliver-before-payment for this batch, with a mandatory reason")
    @RequiresPermission(resource = "sales-contracts", action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<HandoverGrantService.GrantView> grant(@PathVariable UUID orderId, @PathVariable UUID batchId,
            @Valid @RequestBody GrantRequest request, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(grants.view(grants.grant(orderId, batchId, request.reason(), user)));
    }

    @PostMapping("/api/v1/orders/{orderId}/delivery-batches/{batchId}/handover-grants/revocation")
    @Operation(summary = "Revoke the live grant before any goods of this batch have been handed over")
    @RequiresPermission(resource = "sales-contracts", action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<HandoverGrantService.GrantView> revoke(@PathVariable UUID orderId, @PathVariable UUID batchId,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(grants.view(grants.revoke(orderId, batchId, user)));
    }

    @GetMapping({"/api/v1/handover-grants", "/api/v1/orders/{orderId}/handover-grants"})
    @Operation(summary = "Accounting history of grants and revocations, newest grant first",
            description = "Paged with page/size (total count in the page envelope); the per-order route includes "
                    + "every batch of that order. Each row names who granted and revoked it, the order number and the "
                    + "batch number and window.")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<HandoverGrantService.GrantView>> list(@PathVariable(required = false) UUID orderId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(grants.list(orderId, page, size));
    }
}
