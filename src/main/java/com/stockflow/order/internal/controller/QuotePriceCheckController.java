package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.PriceCheckRequests;
import com.stockflow.order.internal.controller.dto.PriceCheckResponses;
import com.stockflow.order.internal.domain.PriceFloorCheck;
import com.stockflow.order.internal.service.PriceReferenceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/quotes/price-check} (pricing plan 2026-12-03 section 1): the reference price, the floor and the
 * verdict of each line Sales are typing, before anything is saved, so the form shows "reference 3,200,000 per carton
 * (customer price) - floor 2,880,000 - threshold 10 %" instead of a bare "needs approval".
 *
 * <p>Under {@code sales-quotes:READ}: it reads prices and writes nothing. Its own class, beside {@link QuoteController}
 * which declares the resource, so it stands apart from the quote endpoints being changed elsewhere. Staff only: the
 * customer, who holds {@code sales-quotes:READ} for its own quotes, never learns a reference or a floor.</p>
 */
@RestController
@Tag(name = "Quotes", description = "Reference and floor prices of quote lines")
class QuotePriceCheckController {

    private final PriceReferenceService references;

    QuotePriceCheckController(PriceReferenceService references) {
        this.references = references;
    }

    @PostMapping("/api/v1/quotes/price-check")
    @Operation(summary = "Reference, floor and verdict per line (14 BR-10, D111): the reference is the customer's own "
            + "price, else the variant's standard price, read at the line's cartons; the floor is reference x (1 - "
            + "threshold); BELOW_FLOOR and NO_REFERENCE need the Sales Manager. Nothing is saved. 404 "
            + "CUSTOMER_NOT_FOUND / VARIANT_NOT_FOUND, 409 CARTON_SPEC_MISSING")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<PriceCheckResponses.Response> check(@Valid @RequestBody PriceCheckRequests.Request request,
                                                      @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PriceReferenceService.Result result = references.check(request.customerId(), request.lines().stream()
                .map(l -> new PriceReferenceService.LineQuery(l.sku(), l.cartons(), l.cartonPrice())).toList());
        return ApiResponse.ok(new PriceCheckResponses.Response(result.customerId(), result.thresholdPercent(),
                result.needsApproval(), result.lines().stream().map(QuotePriceCheckController::line).toList()));
    }

    private static PriceCheckResponses.LineResponse line(PriceReferenceService.LineResult result) {
        PriceFloorCheck.Line check = result.check();
        return new PriceCheckResponses.LineResponse(check.sku(), check.cartons(), check.unitsPerCarton(),
                check.source() == null ? null : check.source().name(), check.referenceUnitPrice(),
                result.referenceCartonPrice(), check.floorUnitPrice(), result.floorCartonPrice(),
                result.enteredCartonPrice(), check.enteredUnitPrice(), result.cartonPriceDivisible(),
                check.discountPercent(), check.verdict().name(), check.needsApproval());
    }
}
