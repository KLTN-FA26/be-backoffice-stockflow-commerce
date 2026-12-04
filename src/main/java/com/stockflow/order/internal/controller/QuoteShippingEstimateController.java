package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.controller.dto.QuoteShippingEstimateRequests;
import com.stockflow.order.internal.controller.dto.QuoteShippingEstimateResponses;
import com.stockflow.order.internal.service.QuoteShippingBudgetService;
import com.stockflow.order.internal.service.QuoteShippingEstimateService;
import com.stockflow.order.spi.QuoteShippingEstimator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The Sales shipping estimate of a quote (HOP-DONG-API-2 SE; QUYET-DINH C4): Sales price the shipping of an offer from
 * how many cartons, m³ and kg its lines make (SE1, at every change of a line) and how many vehicles of each of the
 * active types likely to cost least they would fill (SE2, on request), and read what was kept for a quote (SE3). An
 * estimate: the warehouse loads the real trucks and may combine orders. Staff only - a customer is refused even holding
 * the permission - and never part of the customer's quote.
 *
 * <p>{@code sales-quote-shipping-estimates} is declared once, by {@code QuoteShippingEstimateResourceDeclaration}
 * ({@code PermissionCatalog} refuses a code declared twice), so this controller guards its handlers with it and declares
 * no resource of its own. SE3 sits under the quote's path; it is served here, beside the estimates it reads.</p>
 */
@RestController
@Tag(name = "Quotes", description = "B2B quotes: the Sales shipping estimate")
class QuoteShippingEstimateController {

    private final QuoteShippingEstimateService estimates;
    private final QuoteShippingBudgetService budgets;

    QuoteShippingEstimateController(QuoteShippingEstimateService estimates, QuoteShippingBudgetService budgets) {
        this.estimates = estimates;
        this.budgets = budgets;
    }

    @PostMapping("/api/v1/quote-shipping-estimates/budget")
    @Operation(summary = "Q3: the shipping budget of an offer (VC-3, VC-4, VC-5, VC-10): each planned batch's vehicles "
            + "priced from the vehicle type's rental price (no carrier is asked since 2026-12-02), "
            + "the budget = cost excl. VAT x (1 + contingency), each line's "
            + "share by volume and a suggested surcharge per carton. With quoteId stored as the quote's budget "
            + "estimate (a send needs one made for exactly its offer). Never 422 for what cannot be priced: status "
            + "NOT_PRICED. Staff only, and only who may act for the customer (14 BR-25); 400 VALIDATION_FAILED (no "
            + "address and no province, a split that does not add up), 409 CUSTOMER_OWNED_BY_OTHER_SALES, 404 "
            + "NOT_FOUND / ADDRESS_NOT_FOUND / WAREHOUSE_NOT_FOUND, 422 QUOTE_DELIVERY_ADDRESS_INCOMPLETE, 429 past 20 "
            + "calls a minute")
    @RequiresPermission(resource = OrderResources.QUOTE_SHIPPING_ESTIMATES, action = Action.CREATE)
    @RateLimit(limit = 20, perSeconds = 60, key = RateLimit.Key.USER, bucket = "quote-shipping-budget")
    public ApiResponse<QuoteShippingEstimateResponses.QuoteShippingBudgetResponse> budget(
            @Valid @RequestBody QuoteShippingEstimateRequests.Budget request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(budget(budgets.estimate(user, new QuoteShippingBudgetService.Request(request.quoteId(),
                request.customerId(), request.originWarehouseId(), request.deliveryAddressId(),
                request.deliveryProvinceCode(), request.plannedDeliveryBatches(), request.lines().stream()
                .map(l -> new QuoteShippingBudgetService.RequestLine(l.sku(), l.cartons(), l.batchCartons()))
                .toList(), request.distanceBandCode()))));
    }

    @PostMapping("/api/v1/quote-shipping-estimates/totals")
    @Operation(summary = "SE1: cartons, m³ and kg of the lines, from each SKU's carton in the catalogue (sizes are never "
            + "taken from the request); lines that cannot be measured are listed in missing (NO_CARTON, "
            + "NO_CARTON_SIZE, UNKNOWN_SKU) and left out of the figures. Nothing is stored. Staff only; 400 "
            + "VALIDATION_FAILED, 429 past 120 calls a minute")
    @RequiresPermission(resource = OrderResources.QUOTE_SHIPPING_ESTIMATES, action = Action.CREATE)
    @RateLimit(limit = 120, perSeconds = 60, key = RateLimit.Key.USER, bucket = "quote-shipping-totals")
    public ApiResponse<QuoteShippingEstimateResponses.QuoteShippingTotals> totals(
            @Valid @RequestBody QuoteShippingEstimateRequests.Totals request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(totals(estimates.totals(lines(request.lines()))));
    }

    @Deprecated
    @PostMapping("/api/v1/quote-shipping-estimates/vehicles")
    @Operation(deprecated = true, summary = "Deprecated since the budget (use /budget; its rows never match a send). "
            + "SE2: how many vehicles of each of the active vehicle types likely to cost least (at most "
            + "quote-estimate-max-vehicle-types, ranked by a lower bound of vehicles x rental price) the measurable "
            + "lines fill, cheapest first (complete options first; the first complete, priced one is the suggestion), "
            + "every type planned at once within a short budget - an estimate. With plannedDeliveryBatches > 1 also "
            + "one even batch (each line's cartons over the batches, rounded up). With quoteId the answer is stored as "
            + "the quote's on-demand estimate of its current revision (unless cutOff: every option of a set timed out); "
            + "without, nothing is stored. Staff only, and with quoteId only who may act for its customer (14 BR-25); "
            + "400 VALIDATION_FAILED (a line above 3000 cartons), 404 NOT_FOUND (quoteId), 409 "
            + "CUSTOMER_OWNED_BY_OTHER_SALES / QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE, 422 "
            + "QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE / QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS (above 3000 in all), "
            + "429 past 20 calls a minute")
    @RequiresPermission(resource = OrderResources.QUOTE_SHIPPING_ESTIMATES, action = Action.CREATE)
    @RateLimit(limit = 20, perSeconds = 60, key = RateLimit.Key.USER, bucket = "quote-shipping-vehicles")
    public ApiResponse<QuoteShippingEstimateResponses.QuoteShippingVehicles> vehicles(
            @Valid @RequestBody QuoteShippingEstimateRequests.Vehicles request, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(vehicles(estimates.vehicles(user, request.quoteId(), request.plannedDeliveryBatches(),
                lines(request.lines()))));
    }

    @GetMapping("/api/v1/quotes/{quoteId}/shipping-estimates")
    @Operation(summary = "SE3: the quote's latest on-demand shipping estimate (or null) and the snapshot kept at each "
            + "send, newest first. Staff who may act for the quote's customer (14 BR-25); 404 NOT_FOUND, 409 "
            + "CUSTOMER_OWNED_BY_OTHER_SALES")
    @RequiresPermission(resource = OrderResources.QUOTE_SHIPPING_ESTIMATES, action = Action.READ)
    public ApiResponse<QuoteShippingEstimateResponses.QuoteShippingEstimates> estimates(
            @PathVariable UUID quoteId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        QuoteShippingEstimateService.Estimates found = estimates.estimates(user, quoteId);
        return ApiResponse.ok(new QuoteShippingEstimateResponses.QuoteShippingEstimates(
                found.latestOnDemand() == null ? null : vehicles(found.latestOnDemand()),
                found.sent().stream().map(QuoteShippingEstimateController::snapshot).toList(),
                found.latestBudget() == null ? null : budget(found.latestBudget())));
    }

    private static QuoteShippingEstimateResponses.QuoteShippingBudgetResponse budget(
            QuoteShippingEstimateService.Budget b) {
        return new QuoteShippingEstimateResponses.QuoteShippingBudgetResponse(b.estimateId(), b.quoteId(),
                b.computedAt(), b.computedByName(), b.originWarehouseId(), b.deliveryProvinceCode(), b.routeKind(),
                b.contingencyPercent(), b.status(), b.notPricedReason(),
                new QuoteShippingEstimateResponses.BudgetTotals(b.totals().cartons(), b.totals().volumeM3(),
                        b.totals().weightKg(), b.totals().missing().stream().map(m ->
                        new QuoteShippingEstimateResponses.Missing(m.sku(), m.reason().name())).toList()),
                batches(b.batches()), b.estimatedCost(), b.budget(), budgetLines(b.lines()), b.suggestedFee(),
                b.suggestedDifference(), b.fingerprint(), distanceShippingFee(b.distanceFreight()));
    }

    private static QuoteShippingEstimateResponses.DistanceShippingFee distanceShippingFee(
            QuoteShippingEstimateService.DistanceFreight f) {
        return f == null ? null : new QuoteShippingEstimateResponses.DistanceShippingFee(f.policyId(),
                f.policyVersionNo(), f.status(), f.km(), f.bandCode(), f.bandChosenByHand(), f.batches().stream()
                .map(x -> new QuoteShippingEstimateResponses.DistanceShippingFeeBatch(x.batchNo(), x.volumeM3(),
                        x.dropFee(), x.volumeFee(), x.extraKmFee(), x.subtotal(), x.minimumApplied(), x.fee()))
                .toList(), f.fee(), f.suggestedSurchargePerCarton(), f.unmeasuredSkus(), f.bands().stream()
                .map(b -> new QuoteShippingEstimateResponses.DistanceBand(b.code(), b.fromKm(), b.toKm(), b.dropFee(),
                        b.pricePerM3(), b.pricePerExtraKm(), b.pricePerExtraKm() == null
                                || b.pricePerExtraKm().signum() == 0)).toList());
    }

    private static List<QuoteShippingEstimateResponses.BudgetBatch> batches(
            List<QuoteShippingEstimateService.BudgetBatch> batches) {
        return batches == null ? null : batches.stream().map(x -> new QuoteShippingEstimateResponses.BudgetBatch(
                x.batchNo(), x.cartons(), x.volumeM3(), x.weightKg(), x.status(), x.notPricedReason(),
                x.chosen() == null ? null : new QuoteShippingEstimateResponses.ChosenVehicle(x.chosen().vehicleTypeId(),
                        x.chosen().code(), x.chosen().name(), x.chosen().vehicles(),
                        x.chosen().lastVehicleFillPercent()),
                options(x.options()), x.priceSource(), x.unitPriceExclVat(), x.costExclVat())).toList();
    }

    private static List<QuoteShippingEstimateResponses.BudgetLine> budgetLines(
            List<QuoteShippingEstimateService.LineBudget> lines) {
        return lines == null ? null : lines.stream().map(l -> new QuoteShippingEstimateResponses.BudgetLine(l.sku(),
                l.cartons(), l.batchCartons(), l.cartonVolumeM3(), l.volumeM3(), l.estimable(), l.missingReason(),
                l.budgetShare(), l.budgetPerCarton(), l.suggestedSurchargePerCarton(), l.budgetSurchargePerCarton()))
                .toList();
    }

    // ---- wire format --------------------------------------------------------------------------------------------------

    private static List<QuoteShippingEstimateService.Line> lines(List<QuoteShippingEstimateRequests.Line> lines) {
        return lines.stream().map(l -> new QuoteShippingEstimateService.Line(l.sku(), l.cartons())).toList();
    }

    private static QuoteShippingEstimateResponses.QuoteShippingTotals totals(QuoteShippingEstimateService.Totals t) {
        return new QuoteShippingEstimateResponses.QuoteShippingTotals(t.cartons(), t.volumeM3(), t.weightKg(),
                t.lines().stream().map(l -> new QuoteShippingEstimateResponses.LineTotal(l.sku(), l.cartons(),
                        l.volumeM3(), l.weightKg(), l.estimable())).toList(),
                t.missing().stream().map(m -> new QuoteShippingEstimateResponses.Missing(m.sku(), m.reason().name()))
                        .toList());
    }

    private static QuoteShippingEstimateResponses.QuoteShippingVehicles vehicles(
            QuoteShippingEstimateService.Vehicles v) {
        QuoteShippingEstimateService.BatchTotals b = v.perBatchTotals();
        return new QuoteShippingEstimateResponses.QuoteShippingVehicles(v.estimateId(), v.quoteId(),
                v.plannedDeliveryBatches(), totals(v.totals()), options(v.whole()), options(v.perBatch()),
                b == null ? null : new QuoteShippingEstimateResponses.BatchTotals(b.cartons(), b.volumeM3(),
                        b.weightKg()), v.computedAt(), v.computedByName(), v.cutOff());
    }

    private static QuoteShippingEstimateResponses.QuoteShippingSnapshot snapshot(
            QuoteShippingEstimateService.Snapshot s) {
        return new QuoteShippingEstimateResponses.QuoteShippingSnapshot(s.revision(), s.plannedDeliveryBatches(),
                totals(s.totals()), options(s.whole()), options(s.perBatch()), s.sentAt(), s.sentByName(), s.method(),
                s.status(), s.notPricedReason(), s.routeKind(), s.contingencyPercent(), s.estimatedCost(), s.budget(),
                batches(s.batches()), budgetLines(s.lines()), s.shippingFee(),
                s.surcharges() == null ? null : s.surcharges().stream().map(x ->
                        new QuoteShippingEstimateResponses.SentSurcharge(x.sku(), x.cartons(), x.surchargePerCarton(),
                                x.lineFee())).toList(), s.difference(), s.differencePercent());
    }

    private static List<QuoteShippingEstimateResponses.VehicleOption> options(
            List<QuoteShippingEstimator.VehicleOption> options) {
        return options == null ? null : options.stream().map(o -> new QuoteShippingEstimateResponses.VehicleOption(
                o.vehicleTypeId(), o.code(), o.name(), o.vehicles(), o.lastVehicleFillPercent(), o.unplacedCartons(),
                o.rentalPrice(), o.currency(), o.budgetExhausted(), o.timedOut())).toList();
    }
}
