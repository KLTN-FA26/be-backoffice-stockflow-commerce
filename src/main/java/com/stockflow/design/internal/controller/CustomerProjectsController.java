package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.service.CustomerProjectsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * A customer's design projects for the staff (flow audit 2026-12-03 §7.5): what Sales pick from when they quote or talk
 * about a project. Guarded as reading quote requests, the Sales' permission over the customers' projects; the customer
 * scope is the chat's (16 BR-16), checked in {@link CustomerProjectsService}.
 */
@RestController
@Tag(name = "Design projects")
class CustomerProjectsController {

    private final CustomerProjectsService projects;

    CustomerProjectsController(CustomerProjectsService projects) {
        this.projects = projects;
    }

    @GetMapping("/api/v1/customers/{customerId}/design-projects")
    @Operation(summary = "The customer's design projects, the newest first, each with its approved designs, their "
            + "customer SKU and preview. Back office only (403 FORBIDDEN for a portal account); 404 CUSTOMER_NOT_FOUND "
            + "for a customer the caller may not act for today (16 BR-16). includeArchived=true adds archived projects")
    @RequiresPermission(resource = DesignResources.QUOTE_REQUESTS, action = Action.READ)
    public ApiResponse<List<CustomerProjectsService.Project>> ofCustomer(@PathVariable UUID customerId,
            @RequestParam(defaultValue = "false") boolean includeArchived, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(projects.ofCustomer(user, customerId, includeArchived));
    }
}
