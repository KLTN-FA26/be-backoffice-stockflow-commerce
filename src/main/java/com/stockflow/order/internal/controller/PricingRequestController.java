package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.service.PricingRequestService;
import com.stockflow.order.internal.service.PricingRequestViews;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Sales' pricing requests (quote rework 18/12, HOP-DONG-API §2): "Chốt yêu cầu" confirms one and forwards it to the
 * coordinator; the queues every role reads (the coordinator's step ROUTING, the Accountant's COSTING); a revision, a
 * cancellation, and the coordinator's return from routing. No cost is ever in these answers (costs: §4.3, behind
 * {@code sales-cost-sheets}); producers are hidden from Sales (D10). Staff only.
 */
@RestController
@Tag(name = "Pricing requests", description = "Sales' confirmed requests for a price, routed and costed")
@PermissionResource(
        code = OrderResources.PRICING_REQUESTS,
        group = "Sales",
        label = "Pricing requests",
        route = "/sales/pricing-requests",
        apiPath = "/api/v1/pricing-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class PricingRequestController {

    private final PricingRequestService requests;

    PricingRequestController(PricingRequestService requests) {
        this.requests = requests;
    }

    /** A line Sales confirm. */
    @Schema(name = "PricingRequestLineInput")
    record LineBody(@NotBlank String sku, UUID designId, @Min(1) @Max(1_000_000) int cartons,
                    @NotNull List<@NotNull @Min(0) Integer> batchCartons, UUID amendsOrderLineId) {

        PricingRequestService.LineInput input() {
            return new PricingRequestService.LineInput(sku, designId, cartons, batchCartons, amendsOrderLineId);
        }
    }

    @Schema(name = "CreatePricingRequest")
    record CreateBody(@NotNull UUID requestId, @NotNull PricingRequestSource source, @NotNull UUID customerId,
                      UUID sourceQuoteRequestId, UUID requotedFromQuoteId, UUID requotedFromOrderId,
                      UUID amendsOrderId, @Min(1) @Max(20) int batchCount, LocalDate requestedDeliveryDate,
                      List<LocalDate> deliveryDates, @NotNull UUID deliveryAddressId,
                      @Size(max = 1000) String salesNote,
                      @NotNull @Size(min = 1, max = 50) List<@Valid @NotNull LineBody> lines,
                      @Size(max = 500) String belowMoqNote) {
    }

    @Schema(name = "PricingRequestRevision")
    record ReviseBody(@NotNull Long version, @NotBlank @Size(max = 500) String revisionReason,
                      @Min(1) @Max(20) int batchCount, LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates,
                      @NotNull UUID deliveryAddressId, @Size(max = 1000) String salesNote,
                      @NotNull @Size(min = 1, max = 50) List<@Valid @NotNull LineBody> lines,
                      @Size(max = 500) String belowMoqNote) {
    }

    /** A cancellation, or a return to Sales from a step. */
    @Schema(name = "PricingRequestReason")
    record ReasonBody(@NotNull Long version, @NotBlank @Size(max = 500) String reason) {
    }

    @GetMapping("/api/v1/pricing-requests")
    @Operation(summary = "The pricing requests the caller may read (Sales: the customers they act for). step ROUTING "
            + "= AWAITING_ROUTE (the coordinator's queue), COSTING = AWAITING_COST (the Accountant's); sort "
            + "confirmedAt | dueAt | requestNumber")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.READ)
    public ApiResponse<PageResponse<PricingRequestViews.Row>> list(
            @RequestParam(required = false) List<PricingRequestStatus> status,
            @RequestParam(required = false) PricingRequest.Step step,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size,
            @RequestParam(required = false) String sort,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.list(user, new PricingRequestService.Criteria(status, step, overdue,
                customerId, responsibleToMe, q, Math.max(0, page), Math.min(Math.max(1, size), Pages.MAX_PAGE_SIZE),
                sort)));
    }

    @GetMapping("/api/v1/pricing-requests/status-counts")
    @Operation(summary = "How many requests the caller may read wait in each status, and how many are overdue")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.READ)
    public ApiResponse<Map<String, Long>> statusCounts(@RequestParam(required = false) UUID customerId,
                                                       @RequestParam(defaultValue = "false") boolean responsibleToMe,
                                                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.statusCounts(user, new PricingRequestService.Criteria(null, null, null,
                customerId, responsibleToMe, null, 0, 1, null)));
    }

    @GetMapping("/api/v1/pricing-requests/prefill")
    @Operation(summary = "What the confirm form starts with, from exactly one of quoteRequestId, fromQuoteId, "
            + "fromOrderId, customerId (+ skus), amendsOrderId; nothing is written. 404 NOT_FOUND; 422 "
            + "PRICING_REQUEST_SOURCE_INVALID (details.reason REQUEST_CLOSED | MERGE_PENDING | DESIGN_NOT_APPROVED | "
            + "ORDER_NOT_AMENDABLE)")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.CREATE)
    public ApiResponse<PricingRequestViews.Draft> prefill(@RequestParam(required = false) UUID quoteRequestId,
                                                          @RequestParam(required = false) UUID fromQuoteId,
                                                          @RequestParam(required = false) UUID fromOrderId,
                                                          @RequestParam(required = false) UUID customerId,
                                                          @RequestParam(required = false) List<String> skus,
                                                          @RequestParam(required = false) UUID amendsOrderId,
                                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.prefill(user, new PricingRequestService.PrefillSource(quoteRequestId,
                fromQuoteId, fromOrderId, customerId, skus, amendsOrderId)));
    }

    @GetMapping("/api/v1/pricing-requests/{id}")
    @Operation(summary = "One pricing request: no cost in it; producers null for a caller without "
            + "production-pricing-routes:READ or production-dispatch:READ. 404 PRICING_REQUEST_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.READ)
    public ApiResponse<PricingRequestViews.Detail> get(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.get(user, id));
    }

    @PostMapping("/api/v1/pricing-requests")
    @Operation(summary = "\"Chốt yêu cầu\": confirm a pricing request and forward it to the coordinator "
            + "(AWAITING_ROUTE); from a design request it closes that request. 201; 200 with the request already "
            + "confirmed by the same requestId or from the same design request. A line below its SKU's MOQ is let "
            + "through with belowMoqNote saying why: 400 PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED without one")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.CREATE)
    public ResponseEntity<ApiResponse<PricingRequestViews.Detail>> create(@Valid @RequestBody CreateBody body,
                                                                         @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PricingRequestService.Confirmed confirmed = requests.create(user, new PricingRequestService.Create(
                body.requestId(), body.source(), body.customerId(), body.sourceQuoteRequestId(),
                body.requotedFromQuoteId(), body.requotedFromOrderId(), body.amendsOrderId(), body.batchCount(),
                body.requestedDeliveryDate(), body.deliveryDates(), body.deliveryAddressId(), body.salesNote(),
                body.lines().stream().map(LineBody::input).toList(), body.belowMoqNote()));
        return ResponseEntity.status(confirmed.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ApiResponse.ok(confirmed.request()));
    }

    @PostMapping("/api/v1/pricing-requests/{id}/revisions")
    @Operation(summary = "Sales send a corrected request: a new revision AWAITING_ROUTE, the old one SUPERSEDED. 409 "
            + "PRICING_REQUEST_STATE_INVALID, PRICING_REQUEST_REVISION_NOT_ALLOWED, OPTIMISTIC_LOCK; 400 "
            + "PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED for a line below its SKU's MOQ without belowMoqNote")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.CREATE)
    public ResponseEntity<ApiResponse<PricingRequestViews.Detail>> revise(@PathVariable UUID id,
                                                                         @Valid @RequestBody ReviseBody body,
                                                                         @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PricingRequestViews.Detail revision = requests.revise(user, id, new PricingRequestService.Revise(
                body.version(), body.revisionReason(), body.batchCount(), body.requestedDeliveryDate(),
                body.deliveryDates(), body.deliveryAddressId(), body.salesNote(),
                body.lines().stream().map(LineBody::input).toList(), body.belowMoqNote()));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(revision));
    }

    @PostMapping("/api/v1/pricing-requests/{id}/cancellation")
    @Operation(summary = "Cancel a pricing request no quote was drawn from. 409 PRICING_REQUEST_STATE_INVALID, "
            + "OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_REQUESTS, action = Action.UPDATE)
    public ApiResponse<PricingRequestViews.Detail> cancel(@PathVariable UUID id, @Valid @RequestBody ReasonBody body,
                                                          @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.cancel(user, id, body.version(), body.reason()));
    }

    @PostMapping("/api/v1/pricing-requests/{id}/route-return")
    @Operation(summary = "The coordinator returns an AWAITING_ROUTE request to Sales with a reason. 409 "
            + "PRICING_REQUEST_STATE_INVALID, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.PRICING_ROUTES, action = Action.UPDATE)
    public ApiResponse<PricingRequestViews.Detail> routeReturn(@PathVariable UUID id,
                                                               @Valid @RequestBody ReasonBody body,
                                                               @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.returnToSales(user, id, PricingRequest.Step.ROUTING, body.version(),
                body.reason()));
    }

    @PostMapping("/api/v1/pricing-requests/{id}/cost-return")
    @Operation(summary = "The Accountant returns an AWAITING_COST request to Sales with a reason. 409 "
            + "PRICING_REQUEST_STATE_INVALID, OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.COST_SHEETS, action = Action.CREATE)
    public ApiResponse<PricingRequestViews.Detail> costReturn(@PathVariable UUID id,
                                                              @Valid @RequestBody ReasonBody body,
                                                              @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(requests.returnToSales(user, id, PricingRequest.Step.COSTING, body.version(),
                body.reason()));
    }
}
