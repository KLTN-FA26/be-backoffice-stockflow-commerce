package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.RequoteRequest;
import com.stockflow.order.internal.controller.dto.RequoteResponse;
import com.stockflow.order.internal.service.RequoteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Báo giá lại" (B3.1; BR-Q23; THIET-KE k.4): a returning customer's earlier quote or order drawn up again as a new
 * draft. {@code sales-quotes:CREATE}, as drawing up any draft; a portal customer holds no such right on staff quotes
 * and is refused (403) by the service as well.
 */
@RestController
@RequestMapping("/api/v1/quotes")
@Tag(name = "Quotes")
class QuoteRequoteController {

    private final RequoteService requotes;

    QuoteRequoteController(RequoteService requotes) {
        this.requotes = requotes;
    }

    @PostMapping("/requotes")
    @Operation(summary = "Draw an accepted or converted quote, or an order not cancelled, up again as a new draft of the "
            + "same customer and project: every line at the same cartons, priced at what the customer agreed last time",
            description = "Exactly one of fromQuoteId, fromOrderId. A line whose SKU has no cost in force is left "
                    + "unpriced and a pricing request is opened for it; a price now below its floor is kept and listed "
                    + "in belowFloorLines. No fee line is copied: the draft decides its plate fees as any draft. 400 "
                    + "VALIDATION_FAILED; 403 for a portal customer; 404 no such quote or order; 409 "
                    + "REQUOTE_SOURCE_INVALID with details.reason NOT_ACCEPTED, CANCELLED, OTHER_CUSTOMER (another "
                    + "customer's, or one the caller does not act for) or SKU_INACTIVE (details.skus)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.CREATE)
    public ApiResponse<RequoteResponse> requote(@Valid @RequestBody RequoteRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        RequoteService.Requoted done = requotes.requote(user, new RequoteService.Command(request.fromQuoteId(),
                request.fromOrderId(), request.requestId(), request.customerId()));
        return ApiResponse.ok(new RequoteResponse(QuoteWebMapper.toResponse(done.quote()),
                done.openedCostRequests().stream().map(r -> new RequoteResponse.OpenedCostRequest(r.id(),
                        r.sku(), r.cartons(), r.dueAt(), r.status())).toList(),
                done.belowFloorLines().stream().map(l -> new RequoteResponse.BelowFloorLine(l.lineNo(), l.sku(),
                        l.cartons(), l.unitPrice(), l.floorUnitPrice(), l.suggestedUnitPrice())).toList(),
                done.replayed()));
    }
}
