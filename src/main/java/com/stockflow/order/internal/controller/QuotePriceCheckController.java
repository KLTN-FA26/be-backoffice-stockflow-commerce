package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.PriceCheckRequests;
import com.stockflow.order.internal.controller.dto.PriceCheckResponses;
import com.stockflow.order.internal.service.PriceReferenceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * {@code POST /api/v1/quotes/price-check} (B2.3; KE-HOACH 3.6): the floor, the suggested price and the verdict of each
 * break Sales are typing, before anything is saved - the same computation the send makes.
 *
 * <p>Under {@code sales-quotes:READ}: it reads prices and writes nothing. Staff only: the customer, who holds
 * {@code sales-quotes:READ} for its own quotes, never learns a floor. Never a cost, margin or percent (BR-Q10).</p>
 */
@RestController
@Tag(name = "Quotes", description = "Floor and suggested prices of quote lines")
class QuotePriceCheckController {

    private final PriceReferenceService references;

    QuotePriceCheckController(PriceReferenceService references) {
        this.references = references;
    }

    @PostMapping("/api/v1/quotes/price-check")
    @Operation(summary = "Floor, suggested price and verdict per break (B2.3): each break is read at its cartons from "
            + "the SKU's cost in force and the margin policy; BELOW_FLOOR waits for the Sales Manager when sent, NO_COST "
            + "/ COST_EXPIRED / BELOW_LOWEST_BREAK refuse the send. Nothing is saved. 404 CUSTOMER_NOT_FOUND / "
            + "VARIANT_NOT_FOUND, 409 CARTON_SPEC_MISSING")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<PriceCheckResponses.Response> check(@Valid @RequestBody PriceCheckRequests.Request request,
                                                           @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PriceReferenceService.Result result = references.check(request.customerId(), request.lines().stream()
                .map(l -> new PriceReferenceService.LineQuery(l.sku(), l.cartons(), l.cartonPrice(),
                        l.tiers() == null ? List.of() : l.tiers().stream()
                                .map(t -> new PriceReferenceService.TierQuery(t.cartons(), t.cartonPrice())).toList()))
                .toList());
        return ApiResponse.ok(new PriceCheckResponses.Response(result.customerId(), result.needsApproval(),
                result.ready(), result.tiers().stream().map(t -> new PriceCheckResponses.TierResponse(t.lineNo(),
                        t.sku(), t.cartons(), t.floorCartonPrice(), t.suggestedCartonPrice(), t.costValidUntil(),
                        t.verdict().name())).toList()));
    }
}
