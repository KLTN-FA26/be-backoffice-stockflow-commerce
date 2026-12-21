package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.QuoteRequests;
import com.stockflow.order.internal.controller.dto.QuoteResponse;
import com.stockflow.order.internal.service.QuoteFromPricingRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * HOP-DONG-API 6.1 (D9): the one way a standard quote is born - drawn from a COSTED pricing request. Its own class
 * because the path is the request's while the resource and permission are the quotes' ({@code sales-quotes:CREATE},
 * declared on {@link QuoteController}).
 */
@RestController
@Tag(name = "Quotes")
class QuoteFromPricingRequestController {

    private final QuoteFromPricingRequestService drawing;

    QuoteFromPricingRequestController(QuoteFromPricingRequestService drawing) {
        this.drawing = drawing;
    }

    @PostMapping("/api/v1/pricing-requests/{id}/quote")
    @Operation(summary = "Draw the DRAFT quote of a COSTED pricing request: its lines, cartons, batches and address, "
            + "carton prices suggested from its cost sheets. 201 when drawn, 200 with the live quote it already has. "
            + "409 PRICING_REQUEST_NOT_COSTED; 422 PRICING_REQUEST_SOURCE_INVALID for a SUPPLEMENT request (open it "
            + "from the base quote)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.CREATE)
    public ResponseEntity<ApiResponse<QuoteResponse>> draw(@PathVariable UUID id,
                                                           @Valid @RequestBody(required = false)
                                                           QuoteRequests.Draw request,
                                                           @AuthenticatedUser CurrentUser user) {
        QuoteFromPricingRequestService.Drawn drawn = drawing.draw(user, id, request == null ? null
                : request.validUntil());
        return ResponseEntity.status(drawn.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ApiResponse.ok(QuoteWebMapper.toResponse(drawn.quote())));
    }
}
