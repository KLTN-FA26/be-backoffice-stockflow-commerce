package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.order.internal.controller.dto.QuotePriceReviewMarginsResponse;
import com.stockflow.order.internal.controller.dto.QuoteRequests;
import com.stockflow.order.internal.controller.dto.QuoteResponse;
import com.stockflow.order.internal.controller.dto.QuoteRowResponse;
import com.stockflow.order.internal.controller.dto.QuoteStatusCountsResponse;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteDocumentService;
import com.stockflow.order.internal.service.Quotes;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * B2B quotes (SCRUM-448, 03-state-machines §18): Sales drafts, sends, revises and converts; the customer
 * accepts or asks for changes on the portal.
 *
 * <p>Actions follow V20261017000300: CREATE drafts, UPDATE is Sales handling the quote (edit, send,
 * revise, cancel, convert), APPROVE is the customer's answer and is granted to CUSTOMER only. The service
 * adds what a permission cannot say: a portal user only sees their own quotes once sent and is refused
 * every back-office verb, and only a portal customer answers. Every endpoint keeps scope ALL, the
 * ownership being enforced in the service (the CUSTOMER role's scope is ALL, see {@code ScopeGuards}).</p>
 */
@RestController
@RequestMapping("/api/v1/quotes")
@Tag(name = "Quotes", description = "B2B quotes: tiers, MOQ, payment term, acceptance and conversion to an order")
@PermissionResource(
        code = OrderResources.QUOTES,
        group = "Sales",
        label = "Quotes",
        route = "/sales/quotes",
        apiPath = "/api/v1/quotes",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.APPROVE})
class QuoteController {

    private static final String RESPONSIBLE_TO_ME = "true: only the quotes of the customers the caller owns or covers "
            + "today (role screens Q-1; empty for a caller who owns or covers none)";
    private static final String VALID_UNTIL_TO = "ISO date: only the quotes valid until that day or earlier "
            + "(validUntil <= validUntilTo, a business day in Vietnam)";

    private static final String PROJECT_ID = "Only the quotes of this design project (flow audit 2026-12-03 §2)";

    private static final String LEGACY = "true: only the legacy quotes, drawn up before quotes had a project";

    private final Quotes quotes;
    private final QuoteDocumentService documents;
    /** Role screens Q-1: whose customers "responsibleToMe" keeps, worked out per request (never cached). */
    private final SalesReach reach;

    private final com.stockflow.order.internal.service.QuoteMergeService merges;

    private final com.stockflow.order.internal.service.QuoteSupplementService supplements;

    QuoteController(Quotes quotes, QuoteDocumentService documents, SalesReach reach,
                    com.stockflow.order.internal.service.QuoteMergeService merges,
                    com.stockflow.order.internal.service.QuoteSupplementService supplements) {
        this.merges = merges;
        this.supplements = supplements;
        this.quotes = quotes;
        this.documents = documents;
        this.reach = reach;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Draft a quote; idempotent on requestId")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.CREATE)
    public ApiResponse<QuoteResponse> create(@Valid @RequestBody QuoteRequests.Create request,
                                             @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.create(user, new Quotes.Create(request.requestId(),
                request.customerId(), request.projectId(), new Quotes.Draft(request.validUntil(), request.terms(), QuoteWebMapper.lines(request.lines()),
                request.requestedDeliveryDate(), QuoteWebMapper.fees(request.fees()), request.plannedDeliveryBatches(),
                request.deliveryProvinceCode(), request.deliveryProvinceName(), request.deliveryAddressId(),
                request.originWarehouseId())))));
    }

    @GetMapping
    @Operation(summary = "Quotes, changed last first; a portal customer sees only their own, once sent")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<PageResponse<QuoteRowResponse>> list(
            @RequestParam(name = "status", required = false) List<QuoteStatus> statuses,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @Parameter(description = "PENDING: only drafts waiting for the Sales Manager to approve their prices "
                    + "(14 BR-10); ignored for a portal customer")
            @RequestParam(name = "priceReview", required = false) String priceReview,
            @Parameter(description = RESPONSIBLE_TO_ME)
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @Parameter(description = VALID_UNTIL_TO)
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validUntilTo,
            @Parameter(description = PROJECT_ID) @RequestParam(required = false) UUID projectId,
            @Parameter(description = LEGACY) @RequestParam(defaultValue = "false") boolean legacy,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(quotes.list(user, new Quotes.Criteria(customerId, statuses, search, page,
                size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort, "PENDING".equalsIgnoreCase(priceReview),
                responsibleCustomers(user, responsibleToMe), validUntilTo, projectId, legacy))
                .map(QuoteWebMapper::toResponse));
    }

    @GetMapping("/status-counts")
    @Operation(summary = "How many quotes the list holds under each status, for its status tabs, and how many drafts "
            + "wait for their prices to be approved",
            description = "The same filters, permission and visibility as GET /api/v1/quotes - a portal customer counts "
                    + "only their own quotes, once sent - in one grouped statement. Statuses are counted as the list "
                    + "shows them (a SENT quote past its validity is EXPIRED).")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<QuoteStatusCountsResponse> statusCounts(
            @Parameter(description = "Count only these statuses, as the list's status filter; omitted counts every one")
            @RequestParam(name = "status", required = false) List<QuoteStatus> statuses,
            @Parameter(description = "Only this customer's quotes, as the list; ignored for a portal customer, held to "
                    + "their own")
            @RequestParam(required = false) UUID customerId,
            @Parameter(description = "Part of the quote number, as the list's search")
            @RequestParam(required = false) String search,
            @Parameter(description = "PENDING: count only drafts waiting for the Sales Manager to approve their prices, "
                    + "as the list; ignored for a portal customer")
            @RequestParam(name = "priceReview", required = false) String priceReview,
            @Parameter(description = RESPONSIBLE_TO_ME + "; as the list")
            @RequestParam(defaultValue = "false") boolean responsibleToMe,
            @Parameter(description = VALID_UNTIL_TO + "; as the list")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validUntilTo,
            @Parameter(description = PROJECT_ID + "; as the list") @RequestParam(required = false) UUID projectId,
            @Parameter(description = LEGACY + "; as the list") @RequestParam(defaultValue = "false") boolean legacy,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.statusCounts(user, new Quotes.Criteria(customerId,
                statuses, search, 0, Pages.DEFAULT_PAGE_SIZE, null, "PENDING".equalsIgnoreCase(priceReview),
                responsibleCustomers(user, responsibleToMe), validUntilTo, projectId, legacy))));
    }

    /**
     * QUYET-DINH B4: the customers the caller owns or covers today - not whoever owned one when a quote was drawn up -
     * when {@code responsibleToMe}; null (no filter) otherwise. A caller who owns or covers none: empty.
     */
    private Set<UUID> responsibleCustomers(CurrentUser user, boolean responsibleToMe) {
        return responsibleToMe ? reach.reachOf(user.userId(), null).responsible() : null;
    }

    @GetMapping("/{quoteId}")
    @Operation(summary = "One quote with its lines, tiers, sample status per line and history")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<QuoteResponse> get(@PathVariable UUID quoteId, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.get(user, quoteId)));
    }

    @GetMapping(value = "/{quoteId}/document", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "The quote drawn as a PDF (14 §4.1): the offer as sent, or as accepted once it is; a draft, a "
            + "cancelled and an expired quote say so on the page. A portal customer prints only their own, once sent "
            + "(404 otherwise, as reading it); 503 SELLER_PROFILE_UNAVAILABLE without the seller configured")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ResponseEntity<byte[]> document(@PathVariable UUID quoteId, @AuthenticatedUser CurrentUser user) {
        QuoteDocumentService.Pdf pdf = documents.document(user, quoteId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(pdf.fileName()).build()
                        .toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf.content());
    }

    @PutMapping("/{quoteId}")
    @Operation(summary = "Replace the offer of a DRAFT quote, requested delivery date, delivery plan, delivery address "
            + "and origin warehouse included (omitted clears them). The SHIPPING_FEE line is computed from the lines' "
            + "surcharges (VC-1); 400 QUOTE_SHIPPING_FEE_DERIVED when one is typed beside them")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> edit(@PathVariable UUID quoteId, @Valid @RequestBody QuoteRequests.Edit request,
                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.edit(user, quoteId, request.version(),
                request.projectId(), new Quotes.Draft(request.validUntil(), request.terms(), QuoteWebMapper.lines(request.lines()), request.requestedDeliveryDate(),
                        QuoteWebMapper.fees(request.fees()), request.plannedDeliveryBatches(),
                        request.deliveryProvinceCode(), request.deliveryProvinceName(), request.deliveryAddressId(),
                        request.originWarehouseId(), request.removedOrderLineIds() == null ? List.of()
                        : request.removedOrderLineIds()))));
    }

    @PostMapping("/{baseQuoteId}/supplements")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Flow audit 2026-12-03 §6.2: open the supplementary quote (QT-...-BSn) of the order a "
            + "CONVERTED quote became, while its contract is DRAFT or SENT and nothing of the order is held; it starts "
            + "with every order line kept. The one already open is returned (at most one per order). 409 "
            + "QUOTE_SUPPLEMENT_NOT_ALLOWED (details.reason)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.CREATE)
    public ApiResponse<QuoteResponse> openSupplement(@PathVariable UUID baseQuoteId,
                                                     @Valid @RequestBody QuoteRequests.SupplementOpening request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(supplements.open(user, baseQuoteId, request.requestId(),
                request.validUntil())));
    }

    @PostMapping("/{quoteId}/sending")
    @Operation(summary = "DRAFT -> SENT: the customer sees it on the portal. A quote with a price break below its floor "
            + "stays a DRAFT waiting for the Sales Manager instead: priceReviewPending says which (B2.3, BR-Q11); each "
            + "break keeps the band it was sent with. A break with no cost to price it from answers 409 "
            + "QUOTE_PRICING_NOT_READY (details.lines: lineNo, sku, cartons, reason). Refused "
            + "without its delivery address (422 QUOTE_DELIVERY_ADDRESS_REQUIRED), origin warehouse (422 "
            + "QUOTE_ORIGIN_WAREHOUSE_REQUIRED, 409 QUOTE_ORIGIN_WAREHOUSE_INACTIVE), every line's surcharge (422 "
            + "QUOTE_SHIPPING_SURCHARGE_MISSING) or a budget estimated for exactly this offer (409 "
            + "QUOTE_SHIPPING_ESTIMATE_STALE)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> send(@PathVariable UUID quoteId, @Valid @RequestBody QuoteRequests.Version request,
                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.send(user, quoteId, request.version())));
    }

    @PostMapping("/{quoteId}/price-approval")
    @Operation(summary = "14 BR-10, B2.3: the Sales Manager approves the prices of a quote waiting for approval; it is "
            + "sent at once. Not by whoever sent it for approval (403 QUOTE_PRICE_REVIEW_SELF); not while a customer's "
            + "merge ask waits on it (409 QUOTE_MERGE_ASK_PENDING, details.pendingMergeAsks; the quote's "
            + "pendingMergeAskCount says so beforehand) - Sales absorb or decline the ask and send again; rejecting "
            + "stays open. A price below cost needs a note (400 QUOTE_BELOW_COST_REASON_REQUIRED); noteToSales shows the "
            + "note to Sales. A break whose cost lapsed since answers 409 QUOTE_PRICING_NOT_READY")
    @RequiresPermission(resource = OrderResources.QUOTE_PRICE_APPROVALS, action = Action.APPROVE)
    public ApiResponse<QuoteResponse> approvePrice(@PathVariable UUID quoteId,
                                                   @Valid @RequestBody QuoteRequests.PriceApproval request,
                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.approvePrice(user, quoteId, request.version(),
                request.note(), Boolean.TRUE.equals(request.noteToSales()))));
    }

    @GetMapping("/{quoteId}/price-review/margins")
    @Operation(summary = "B2.3 (KE-HOACH 3.8), D1: the quote's latest price review with each break's cost, floor, "
            + "suggested price, markup pair, layer and margin - of now while it waits (what approving freezes), of the "
            + "approval once approved - beside the submitted cost, floor and zone; for the Sales Manager only")
    @RequiresPermission(resource = OrderResources.QUOTE_PRICE_APPROVALS, action = Action.APPROVE)
    public ApiResponse<QuotePriceReviewMarginsResponse> priceReviewMargins(@PathVariable UUID quoteId,
                                                                          @AuthenticatedUser CurrentUser user) {
        Quotes.PriceReviewMargins m = quotes.priceReviewMargins(user, quoteId);
        return ApiResponse.ok(new QuotePriceReviewMarginsResponse(m.quoteId(), m.reviewId(), m.revision(),
                m.outcome(), m.figuresAt(), m.ready(), m.belowCost(), m.dueAt(), m.lines().stream().map(l ->
                new QuotePriceReviewMarginsResponse.Line(l.lineNo(), l.sku(), l.minCartons(), l.price(), l.unitCost(),
                        l.floorPrice(), l.suggestedPrice(), l.minMarkupPercent(), l.targetMarkupPercent(), l.layer(),
                        l.marginOnPrice(), l.marginAmount(), l.zone(), l.submittedUnitCost(),
                        l.submittedFloorPrice(), l.submittedZone())).toList(),
                m.plateFees().stream().map(p -> new QuotePriceReviewMarginsResponse.PlateFee(p.lineNo(), p.sku(),
                        p.price(), p.plateCost(), p.zone(), p.submittedPlateCost(), p.submittedZone(),
                        p.makings().stream().map(k -> new QuotePriceReviewMarginsResponse.Making(k.plateSetId(),
                                k.cause(), k.cost())).toList(), p.makingsChanged())).toList()));
    }

    @PostMapping("/{quoteId}/price-rejection")
    @Operation(summary = "14 BR-10: the Sales Manager rejects the prices, saying why; the draft goes back to Sales")
    @RequiresPermission(resource = OrderResources.QUOTE_PRICE_APPROVALS, action = Action.APPROVE)
    public ApiResponse<QuoteResponse> rejectPrice(@PathVariable UUID quoteId,
                                                  @Valid @RequestBody QuoteRequests.PriceRejection request,
                                                  @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.rejectPrice(user, quoteId, request.version(),
                request.reason())));
    }

    @PostMapping("/{quoteId}/price-review-withdrawal")
    @Operation(summary = "14 BR-10: Sales takes back a quote waiting for its prices to be approved, to change it")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> withdrawPriceReview(@PathVariable UUID quoteId,
                                                          @Valid @RequestBody QuoteRequests.Version request,
                                                          @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.withdrawPriceReview(user, quoteId, request.version())));
    }

    @PostMapping("/{quoteId}/acceptance")
    @Operation(summary = "The customer accepts within the validity, at the cartons offered (VC-16: 409 "
            + "QUOTE_ACCEPTANCE_CARTONS_FIXED for other cartons) and to the delivery address on the quote (VC-8)")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.APPROVE)
    public ApiResponse<QuoteResponse> accept(@PathVariable UUID quoteId,
                                             @Valid @RequestBody QuoteRequests.Acceptance request,
                                             @AuthenticatedUser CurrentUser user) {
        Map<UUID, Integer> quantities = new LinkedHashMap<>();
        if (request.lines() != null) {
            request.lines().forEach(line -> quantities.merge(line.lineId(), line.cartons(), (a, b) -> b));
        }
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.accept(user, quoteId,
                new Quotes.Acceptance(request.version(), quantities))));
    }

    @PostMapping("/{quoteId}/change-request")
    @Operation(summary = "The customer asks for changes, saying what")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.APPROVE)
    public ApiResponse<QuoteResponse> requestChanges(@PathVariable UUID quoteId,
                                                     @Valid @RequestBody QuoteRequests.Feedback request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.requestChanges(user, quoteId, request.version(),
                request.feedback())));
    }

    @PostMapping("/{quoteId}/revision")
    @Operation(summary = "CHANGES_REQUESTED -> DRAFT, the next revision")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> reopen(@PathVariable UUID quoteId, @Valid @RequestBody QuoteRequests.Version request,
                                             @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.reopen(user, quoteId, request.version())));
    }

    @PostMapping("/{quoteId}/merge-asks/{requestId}/absorption")
    @Operation(summary = "Flow audit 2026-12-03 §4.4: merge the customer's merge ask into the quote at its version - "
            + "a draft (a waiting price review is withdrawn) or one asked to change (reopened, the next revision); "
            + "the request closes as MERGED. Again on an ask merged into this quote: the quote, unchanged. 409 "
            + "QUOTE_MERGE_ASK_NOT_PENDING, QUOTE_MERGE_CONVERT_FIRST (accepted), QUOTE_MERGE_TARGET_INVALID")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> absorbMergeAsk(@PathVariable UUID quoteId, @PathVariable UUID requestId,
                                                     @Valid @RequestBody QuoteRequests.Version request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(merges.absorb(user, quoteId, requestId, request.version())));
    }

    @PostMapping("/{quoteId}/merge-asks/{requestId}/decline")
    @Operation(summary = "Flow audit 2026-12-03 §4.4: decline the customer's merge ask with a reason they read; it "
            + "becomes a request of its own, or closes when its address has one open. 409 QUOTE_MERGE_ASK_NOT_PENDING")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> declineMergeAsk(@PathVariable UUID quoteId, @PathVariable UUID requestId,
                                                      @Valid @RequestBody QuoteRequests.MergeDecline request,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(merges.decline(user, quoteId, requestId, request.reason())));
    }

    @PostMapping("/{quoteId}/withdrawal")
    @Operation(summary = "SENT -> DRAFT: Sales take a sent quote back to revise it, with a reason the customer reads "
            + "(flow audit 2026-12-03 §5). The next revision; the customer keeps reading the offer last sent and "
            + "cannot answer it meanwhile (409 QUOTE_BEING_REVISED). 409 QUOTE_EXPIRED past its validity")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> withdraw(@PathVariable UUID quoteId,
                                               @Valid @RequestBody QuoteRequests.Withdrawal request,
                                               @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.withdraw(user, quoteId, request.version(),
                request.reason())));
    }

    @PostMapping("/{quoteId}/cancellation")
    @Operation(summary = "Cancel a DRAFT quote, or an ACCEPTED one only when a SKU on it stopped, with a reason the "
            + "customer reads")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.UPDATE)
    public ApiResponse<QuoteResponse> cancel(@PathVariable UUID quoteId,
                                             @Valid @RequestBody QuoteRequests.Cancellation request,
                                             @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.cancel(user, quoteId, request.version(),
                request.reason())));
    }

    @PostMapping("/{quoteId}/conversion")
    @Operation(summary = "ACCEPTED -> CONVERTED: place the one sales order at the accepted quantities and prices, to "
            + "the delivery address the customer accepted (VC-8; 409 QUOTE_DELIVERY_ADDRESS_FIXED for another, 422 "
            + "QUOTE_CONVERSION_ADDRESS_REQUIRED for a quote without one and no shippingAddressId); a repeat returns "
            + "the same order")
    // Decision 2026-10-17: converting an accepted quote is the coordinator's work as much as Sales' - its own
    // resource, so the coordinator need not hold the right to edit quotes, and no customer holds it.
    @RequiresPermission(resource = OrderResources.QUOTE_CONVERSIONS, action = Action.CREATE)
    public ApiResponse<QuoteResponse> convert(@PathVariable UUID quoteId,
                                              @Valid @RequestBody QuoteRequests.Conversion request,
                                              @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(QuoteWebMapper.toResponse(quotes.convert(user, quoteId,
                new Quotes.Conversion(request.version(), request.shippingAddressId(), request.billingAddressId()))));
    }
}
