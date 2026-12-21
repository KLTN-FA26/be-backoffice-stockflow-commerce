package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.controller.dto.ReorderDraftResponse;
import com.stockflow.order.internal.service.ReorderDrafts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * "Đặt lại": the prefill of a new quote request from one of the signed-in customer's own orders. Read with the grant
 * the customer reads their orders with ({@code sales-orders:READ}, own scope); the customer is resolved from the
 * sign-in, never from the request, so another customer's order is a 404 like one that does not exist.
 */
@RestController
@RequestMapping("/api/v1/orders/me")
@Tag(name = "Orders")
class ReorderDraftController {

    private final ReorderDrafts drafts;
    private final CustomerService customers;

    ReorderDraftController(ReorderDrafts drafts, CustomerService customers) {
        this.drafts = drafts;
        this.customers = customers;
    }

    @GetMapping("/{orderId}/reorder-draft")
    @Operation(summary = "What a new quote request would ask for to order again what this order held, grouped by "
            + "design project, each line saying whether it can still be asked for")
    @RequiresPermission(resource = OrderResources.ORDERS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<ReorderDraftResponse> reorderDraft(@PathVariable UUID orderId,
                                                          @AuthenticatedUser CurrentUser user) {
        UUID customerId = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND)).customerId();
        ReorderDrafts.Draft draft = drafts.of(customerId, orderId);
        return ApiResponse.ok(new ReorderDraftResponse(draft.orderId(), draft.deliveryAddressId(),
                draft.desiredBatchCount(),
                draft.projects().stream().map(p -> new ReorderDraftResponse.Project(p.projectId(), p.projectName(),
                        p.projectStatus(), p.lines().stream().map(ReorderDraftController::line).toList())).toList(),
                draft.withoutProject().stream().map(ReorderDraftController::line).toList()));
    }

    private static ReorderDraftResponse.Line line(ReorderDrafts.Line l) {
        return new ReorderDraftResponse.Line(l.sku(), l.designName(), l.designId(), l.designSnapshotId(), l.cartons(),
                l.unitsPerCarton(), l.requestable(), l.blocked() == null ? null : l.blocked().name(),
                l.purchasability());
    }
}
