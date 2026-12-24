package com.stockflow.order.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.PlaceOrderCommand;
import com.stockflow.order.internal.domain.PriceTier;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.MergeTargets;
import com.stockflow.order.internal.domain.PlateFeeRule;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.BandSnapshot;
import com.stockflow.order.internal.domain.QuoteFloorCheck;
import com.stockflow.order.internal.domain.QuotePriceReviews;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.QuoteSearch;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import com.stockflow.contracts.CustomerActedOnQuote;
import org.springframework.context.ApplicationEventPublisher;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Quotes on one transaction per use case (SCRUM-448).
 *
 * <p><b>Accept</b> checks, under the quote's row lock: the version the customer saw, the validity
 * (BR-ORD-008) and an ACTIVE customer still allowed the quote's payment term (BR-ORD-007). Print samples are
 * approved on the Production Order, outside the quote (kltn-docs 17), so acceptance does not wait for one.</p>
 *
 * <p><b>Convert</b> places the order through {@link QuotedOrders} in the same transaction, at the
 * quantities and prices fixed at acceptance and to the address the customer accepted on the quote (VC-8), with a
 * request id derived from the quote: a second call — or a concurrent one waiting on the row lock — finds the quote
 * CONVERTED and returns its order, and even a call that slipped past the lock would hit the order's request-id
 * idempotency. If placing fails (stock, credit terms, addresses) the whole conversion rolls back and the quote stays
 * ACCEPTED.</p>
 *
 * <p><b>Active SKUs only</b> (review of #109, item 6; BR-PRD-005): drafting, revising, sending, accepting and
 * converting each ask again whether every SKU on the quote is still ACTIVE, the answer held until the step
 * commits. An old quote is no exception. A line at fault is named; Sales puts an active SKU on it and sends
 * the quote again - nothing is substituted. Orders already placed carry on whatever happens to the product.</p>
 *
 * <p><b>The customer's own SKUs, by the carton</b> (4B-2; kltn-docs 14 BR-04, BR-07, BR-08, 13 BR-02): drafting,
 * revising, sending, accepting and converting each ask again that every SKU on the quote is one of this customer's own
 * - another customer's answers as if it did not exist, a stock variant or blank is refused - and a line is written in
 * the SKU's one carton unit, its pieces per carton fixed on the line. A line Sales leave unpriced starts from its
 * suggested price - its cost and margin band at the line's cartons (B2.3) - and stays unpriced while the SKU has no cost
 * in force. A quote drafted before on blanks and designs
 * is kept to read (QD-16): it is not sent, accepted or converted, and an accepted one may be cancelled for that
 * alone.</p>
 *
 * <p><b>Prices the Sales Manager approves</b> (14 BR-10 as changed on 2026-11-26, replacing decision D-1's alert after
 * the send; B2.3, ADR-0021): sending measures every price break against its band ({@link QuoteFloorCheck}) and keeps
 * the band on the break (KE-HOACH 3.7); a break with no cost to measure it by refuses the send
 * ({@code QUOTE_PRICING_NOT_READY}), and a quote with a break below its floor stays a DRAFT waiting for the Sales Manager ({@code ordering.quote_price_review}), locked until approved - sent at once, as
 * the Sales account that asked - rejected or withdrawn. Whoever asked does not decide. The customer, who never sees a draft, sees nothing
 * of it.</p>
 *
 * <p><b>VAT and fee lines</b> (4B-3; kltn-docs 14 BR-09, BR-17, BR-20, BR-21): every line copies its product's tax
 * class and that class's rate with its price; a SKU produced for the first time gets a plate-fee line the system adds
 * and Sales prices. A quote is sent once every line is priced and taxed and every fee line has its amount. The totals -
 * goods, fees, VAT, the total with it - are read line by line, each line's VAT rounded to the dong, and the order the
 * quote becomes keeps all of it.</p>
 *
 * <p><b>Drawn from a pricing request</b> (quote rework 18/12, ADR-0022; D8, D9, D12, D16): a standard quote is born
 * only from a COSTED pricing request ({@link QuoteFromPricingRequestService}) and carries its lines, cartons, batches
 * and delivery address, which Sales never edit: they price each line with one carton price (and an optional surcharge)
 * and the plate fees. The unit cost the Accountant entered includes the freight, so there is no origin warehouse, no
 * shipping estimate, no shipping surcharge and no SHIPPING_FEE line on a new quote (a quote of before keeps what it
 * has). A newer revision of the request replaces the quote's on a DRAFT by a rebase; a quote whose request was
 * superseded is not sent. The customer accepts the address with the offer (VC-8) and exactly the cartons offered
 * (VC-16); the order is delivered to that address, never to a default one.</p>
 */
@Service
@Transactional
class QuoteService implements Quotes {

    private static final Logger log = LoggerFactory.getLogger(QuoteService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final SortWhitelist SORT = SortWhitelist
            .of("createdAt", "validUntil", "quoteNumber", "status")
            .withDefaultUpdated();

    private final QuoteRepository quotes;
    private final QuoteSearch search;
    private final CustomerService customers;
    private final UomConversionService units;
    private final QuotedOrders quotedOrders;
    private final OrderService orders;
    private final ObjectMapper json;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final ProductService products;

    private final com.stockflow.product.api.CustomerSkus customerSkus;
    private final com.stockflow.order.internal.domain.TaxRates taxRates;
    /** B2.5: the plate sets a plate fee is decided by (KE-HOACH 3.11.5). */
    private final PlateFees plates;
    private final PlateWorks plateWorks;
    private final com.stockflow.design.api.SkuDesigns skuDesigns;
    private final com.stockflow.identity.api.IdentityService identities;
    private final LineNames lineNames;
    private final QuotePriceReviews priceReviews;
    /**
     * B2.3 (ADR-0021): the costs and margin policy every break is priced and measured from - read at each check, so a
     * policy change moves drafts at once and never a quote already sent.
     */
    private final MarginPolicyReader marginPolicies;
    /** 14 BR-25, BR-26: who may work on a customer's quotes, and whose customer it is when one is drawn up. */
    private final CustomerOwnership ownership;
    /** Quote rework 18/12 (D9): the pricing request a quote is drawn from, rebased on and sent against. */
    private final com.stockflow.order.internal.domain.PricingRequestRepository pricingRequests;
    /** The customer's delivery addresses as a merge ask names them (§6.6). */
    private final DeliveryAddressSnapshots addresses;
    /** The revisions of a request's root, for the pending revision a quote waits to be rebased on (6.7). */
    private final com.stockflow.order.internal.repository.PricingRequestQueries pricingQueries;
    /** Flow audit 2026-12-03 §2: the design project a quote is drawn up for - the customer's, and named on the quote. */
    private final com.stockflow.design.api.CustomerDesigns customerDesigns;

    QuoteService(QuoteRepository quotes, QuoteSearch search, CustomerService customers,
                 UomConversionService units, QuotedOrders quotedOrders, OrderService orders, ObjectMapper json,
                 Clock clock, ApplicationEventPublisher events, ProductService products,
                 com.stockflow.product.api.CustomerSkus customerSkus,
                 com.stockflow.order.internal.domain.TaxRates taxRates,
                 PlateFees plates, PlateWorks plateWorks,
                 com.stockflow.design.api.SkuDesigns skuDesigns,
                 com.stockflow.identity.api.IdentityService identities, LineNames lineNames,
                 QuotePriceReviews priceReviews, MarginPolicyReader marginPolicies,
                 CustomerOwnership ownership,
                 com.stockflow.order.internal.domain.PricingRequestRepository pricingRequests,
                 DeliveryAddressSnapshots addresses,
                 com.stockflow.order.internal.repository.PricingRequestQueries pricingQueries,
                 com.stockflow.design.api.CustomerDesigns customerDesigns) {
        this.customerDesigns = customerDesigns;
        this.priceReviews = priceReviews;
        this.marginPolicies = marginPolicies;
        this.ownership = ownership;
        this.pricingRequests = pricingRequests;
        this.addresses = addresses;
        this.pricingQueries = pricingQueries;
        this.lineNames = lineNames;
        this.skuDesigns = skuDesigns;
        this.identities = identities;
        this.customerSkus = customerSkus;
        this.taxRates = taxRates;
        this.plates = plates;
        this.plateWorks = plateWorks;
        this.events = events;
        this.products = products;
        this.quotes = quotes;
        this.search = search;
        this.customers = customers;
        this.units = units;
        this.quotedOrders = quotedOrders;
        this.orders = orders;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Quote rework 18/12 (THIET-KE-BE §1.5, HOP-DONG-API 6.1): the DRAFT drawn from a COSTED pricing request - its
     * lines, cartons, batch split, address and project as the request froze them, each line at its suggested price from
     * the request's own sheets (rounded as today), which Sales may change. The caller ({@link
     * QuoteFromPricingRequestService}) holds the request's row lock, has checked it has no live quote, and moves it to
     * QUOTED in the same transaction.
     *
     * @param requestKey the quote's idempotency key, derived from the request
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "quote", resourceId = "#result?.id()")
    public QuoteView drawUp(CurrentUser user, com.stockflow.order.internal.domain.PricingRequest request,
                            UUID requestKey, Instant validUntil) {
        ScopeGuards.requireBackOffice(user);
        requireNewWorkFor(request.customerId());
        // 14 BR-25: the owner, their cover, a manager - or anyone while the customer has no active owner.
        ownership.requireMayActFor(user, request.customerId());
        Instant until = validUntil != null ? validUntil : clock.instant().plus(DEFAULT_VALIDITY);
        Draft draft = new Draft(until, null, request.lines().stream()
                .map(line -> new Line(line.sku(), line.cartons(), List.of(), true, line.batchCartons(), null, null,
                        line.amendsOrderLineId()))
                .toList(), request.requestedDeliveryDate(), List.of(), request.batchCount(), null, null, null, null);
        if (request.projectId() == null) {
            // Confirmation resolves it (PricingRequestService.projectOfLines); a row from before that has none.
            throw new BusinessException(ErrorCode.PRICING_REQUEST_PROJECT_UNRESOLVED, "Pricing request "
                    + request.requestNumber() + " names no design project");
        }
        Quote.Offer offer = offer(request.customerId(), request.projectId(), draft, PlateFeeScope.NEW, request);
        requireActiveSkus(null, offer);
        Quote quote = Quote.drawFrom(Identifiers.newId(), quotes.nextNumber(today()), requestKey, request, offer,
                ownership.ownerAtDrawingUp(request.customerId()));
        quotes.save(quote);
        transition(quote, 1, null, QuoteStatus.DRAFT, null, null, clock.instant(), user.userId());
        log.info("Quote {} drawn from pricing request {} ({} line(s))", quote.quoteNumber(), request.requestNumber(),
                offer.lines().size());
        return view(quote);
    }

    /** HOP-DONG-API 6.1: a quote drawn without a validity is valid for 14 days. */
    static final java.time.Duration DEFAULT_VALIDITY = java.time.Duration.ofDays(14);

    /**
     * HOP-DONG-API 6.2: Sales price a quote drawn from a request - per line exactly one carton price and a surcharge,
     * the plate fees, the validity and terms; everything else is the request's. A line is named by its quote line id or
     * by the request line it prices ({@code QUOTE_LINE_FROM_PRICING_REQUEST} for anything else, and for a line left
     * out).
     */
    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView edit(CurrentUser user, UUID quoteId, long version, PricedEdit edit) {
        Objects.requireNonNull(edit, "edit");
        Quote current = quotes.findById(quoteId).orElseThrow(() -> new NotFoundException("quote", quoteId));
        if (current.pricingRequestId() == null) {
            throw Quote.lineNotFromRequestOf(current.quoteNumber());
        }
        return editAs(user, quoteId, version, null, pricedDraft(current, edit));
    }

    /**
     * The draft a priced edit makes of {@code quote}: its own lines, in their order, each at the price Sales gave it.
     */
    private static Draft pricedDraft(Quote quote, PricedEdit edit) {
        Map<UUID, PricedLine> byId = new java.util.HashMap<>();
        for (PricedLine priced : edit.lines() == null ? List.<PricedLine>of() : edit.lines()) {
            boolean known = quote.offer().lines().stream().anyMatch(line -> line.id().equals(priced.lineId())
                    || priced.lineId() != null && priced.lineId().equals(line.pricingRequestLineId()));
            if (!known || byId.put(priced.lineId(), priced) != null) {
                throw Quote.lineNotFromRequest(priced.lineId(), "Line " + priced.lineId() + " is not a line of quote "
                        + quote.quoteNumber() + "'s pricing request, or is priced twice");
            }
        }
        List<Line> lines = new ArrayList<>();
        java.util.Set<UUID> removing = new java.util.HashSet<>(edit.removedOrderLineIds() == null ? List.of()
                : edit.removedOrderLineIds());
        for (QuoteLine line : quote.offer().lines()) {
            if (line.amendment() != null && line.amendment().role() == QuoteLine.LineRole.KEEP) {
                if (removing.contains(line.amendment().orderLineId())) {
                    continue;   // a supplement removing the order line it kept (6.2): not sent back as kept
                }
                lines.add(new Line(line.sku().code(), line.quantity(), List.of(), true, line.batchCartons(), null,
                        null, line.amendment().orderLineId()));
                continue;
            }
            PricedLine priced = byId.containsKey(line.id()) ? byId.get(line.id())
                    : byId.get(line.pricingRequestLineId());
            if (priced == null) {
                throw Quote.lineNotFromRequest(line.pricingRequestLineId(), "Line " + line.lineNo() + " of quote "
                        + quote.quoteNumber() + " has no price in the edit");
            }
            lines.add(new Line(line.sku().code(), line.quantity(), List.of(), false, line.batchCartons(), null,
                    priced.cartonPrice(), line.amendment() == null ? null : line.amendment().orderLineId(),
                    priced.cartonSurchargePerCarton(), priced.cartonSurchargeReason()));
        }
        Quote.Offer offer = quote.offer();
        return new Draft(edit.validUntil(), edit.terms(), lines, offer.requestedDeliveryDate(),
                edit.fees() == null ? List.of() : edit.fees(), offer.plannedDeliveryBatches(), null, null, null, null,
                edit.removedOrderLineIds() == null ? List.of() : edit.removedOrderLineIds());
    }

    /**
     * HOP-DONG-API 6.3 (D12): a DRAFT taken onto a newer COSTED revision of its own request - after changes were asked
     * or a merge ask was absorbed. Its lines become the revision's; a line keeps its carton price where its SKU stays,
     * a new one starts at its suggested price; plate fees and surcharges carry over by SKU. Lock order: quote, then the
     * target request, then the current one - both locked before they are read, so the revision checks
     * ({@link Quote#rebase}) judge the rows as they stand.
     */
    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView rebase(CurrentUser user, UUID quoteId, long version, UUID pricingRequestId) {
        return backOffice(user, quoteId, version, quote -> {
            com.stockflow.order.internal.domain.PricingRequest newer = pricingRequests.findForUpdate(pricingRequestId)
                    .orElseThrow(() -> new NotFoundException("pricing-request", pricingRequestId));
            com.stockflow.order.internal.domain.PricingRequest current = quote.pricingRequestId() == null ? null
                    : quote.pricingRequestId().equals(newer.id()) ? newer
                    : pricingRequests.findForUpdate(quote.pricingRequestId()).orElse(null);
            Map<String, QuoteLine> kept = new java.util.HashMap<>();
            quote.offer().lines().forEach(line -> kept.put(line.sku().code(), line));
            List<Line> lines = newer.lines().stream().map(asked -> {
                QuoteLine before = kept.get(asked.sku());
                BigDecimal cartonPrice = before == null || !before.priced() ? null : before.priceFor(before.quantity())
                        .amount().multiply(BigDecimal.valueOf(before.unitsPerCarton()));
                return new Line(asked.sku(), asked.cartons(), List.of(), true, asked.batchCartons(), null,
                        cartonPrice, asked.amendsOrderLineId(),
                        before == null ? null : com.stockflow.order.internal.domain.CartonSurcharge
                                .perCartonOf(before.cartonSurcharge()),
                        before == null ? null : com.stockflow.order.internal.domain.CartonSurcharge
                                .reasonOf(before.cartonSurcharge()));
            }).toList();
            List<Fee> fees = quote.offer().fees().stream()
                    .filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                            && kept.containsKey(fee.sku().code()) && !fee.prefilled())
                    .map(fee -> new Fee(fee.kind(), fee.sku().code(), fee.amount() == null ? null
                            : fee.amount().amount(), fee.taxRate()))
                    .toList();
            Draft draft = new Draft(quote.offer().validUntil().isAfter(clock.instant()) ? quote.offer().validUntil()
                    : clock.instant().plus(DEFAULT_VALIDITY), quote.offer().terms(), lines,
                    newer.requestedDeliveryDate(), fees, newer.batchCount(), null, null, null, null);
            Quote.Offer offer = offer(quote.customerId(), quote.projectId(), draft,
                    PlateFeeScope.editing(quote.offer(), null, true), newer);
            requireActiveSkus(quote.quoteNumber(), offer);
            quote.rebase(current, newer, offer);
            // The revision is now the quote's (QUOTED); the one it leaves was superseded by it already.
            newer.quoted(clock.instant());
            pricingRequests.save(newer);
        }, null);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<Row> list(CurrentUser user, Criteria criteria) {
        Optional<UUID> own = portalCustomer(user);
        if (criteria.reachesNoCustomer()) {
            // Role screens Q-1: asked for their customers, the caller answers for none - never every quote. The page and
            // the sort are still checked, so a request out of range is the same 400 either way.
            Pages.of(criteria.page(), criteria.size(), SORT.parse(criteria.sort()));
            return PageResponse.empty(criteria.page(), criteria.size());
        }
        Instant now = clock.instant();
        var page = search.search(searchCriteria(own, criteria, now), Pages.of(criteria.page(), criteria.size(),
                SORT.parse(criteria.sort())));
        // The validity each revising row was last sent with, for the whole page in one statement: read row by row it
        // was a history query and a quote load per revising quote listed.
        Map<UUID, Instant> lastSentValidUntil = own.isEmpty() ? Map.of() : search.lastSentValidUntil(
                page.getContent().stream().filter(r -> r.status() == QuoteStatus.DRAFT && r.sentAt() != null)
                        .map(QuoteSearch.Row::id).toList());
        Map<UUID, RowSummary> summaries = summaries(page.getContent(), own.isPresent());
        // Whose each row is and the order it became, for the whole page in two statements: the list named neither, and
        // a screen looked each customer up per row.
        Map<UUID, com.stockflow.customer.api.CustomerLabel> labels = page.getContent().isEmpty() ? Map.of()
                : customers.labels(page.getContent().stream().map(QuoteSearch.Row::customerId)
                        .filter(Objects::nonNull).distinct().toList());
        List<UUID> orderIds = page.getContent().stream().map(QuoteSearch.Row::convertedOrderId)
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, QuoteSearch.ConvertedOrderRef> converted = orderIds.isEmpty() ? Map.of()
                : search.convertedOrders(orderIds);
        // Flow audit 2026-12-03 §2.3: the project of each row, named for the whole page in one statement.
        Map<UUID, com.stockflow.design.api.CustomerDesign> projects = customerDesigns.projects(page.getContent()
                .stream().map(QuoteSearch.Row::projectId).filter(Objects::nonNull).distinct().toList());
        // Owner decision 2026-12-04 (Q7): the merge asks that stop each staff draft being sent or approved, for the whole
        // page in one statement.
        Map<UUID, Integer> waitingAsks = own.isPresent() ? Map.of() : mergeAsksWaiting(page.getContent().stream()
                .filter(r -> r.status() == QuoteStatus.DRAFT && r.projectId() != null)
                .flatMap(r -> r.baseQuoteId() == null ? java.util.stream.Stream.of(r.id())
                        : java.util.stream.Stream.of(r.id(), r.baseQuoteId())).distinct().toList());
        return Pages.toResponse(page.map(r -> {
            boolean revising = own.isPresent() && r.status() == QuoteStatus.DRAFT && r.sentAt() != null;
            QuoteStatus status = revising ? QuoteStatus.CHANGES_REQUESTED
                    : r.status() == QuoteStatus.SENT && !now.isBefore(r.validUntil()) ? QuoteStatus.EXPIRED : r.status();
            RowSummary summary = summaries.get(r.id());
            com.stockflow.customer.api.CustomerLabel label = r.customerId() == null ? null : labels.get(r.customerId());
            QuoteSearch.ConvertedOrderRef order = r.convertedOrderId() == null ? null
                    : converted.get(r.convertedOrderId());
            // 17 §5.2: the customer meets the order once its contract is sent, not while it is drafted - as view().
            boolean orderShown = order != null
                    && !(own.isPresent() && com.stockflow.order.api.OrderStatus.DRAFT.name().equals(order.status()));
            return new Row(r.id(), r.quoteNumber(), r.customerId(), status, revising ? r.revision() - 1 : r.revision(),
                    revising ? lastSentValidUntil.getOrDefault(r.id(), r.validUntil()) : r.validUntil(), r.sentAt(),
                    r.convertedOrderId(), r.createdAt(), r.version(), summary == null ? null : summary.total(),
                    summary == null ? null : summary.lineCount(), summary == null ? null : summary.firstItemName(),
                    label == null ? null : label.name(), label == null ? null : label.code(),
                    orderShown ? order.orderNumber() : null, own.isEmpty() && r.priceReviewPending(),
                    orderShown ? com.stockflow.order.api.OrderStatus.valueOf(order.status()) : null, r.projectId(),
                    r.projectId() == null || !projects.containsKey(r.projectId()) ? null
                            : projects.get(r.projectId()).name(), r.projectId() == null, r.kind(), r.baseQuoteId(),
                    r.status() != QuoteStatus.DRAFT || r.projectId() == null ? 0
                            : waitingAsks.getOrDefault(r.id(), 0) + (r.baseQuoteId() == null ? 0
                            : waitingAsks.getOrDefault(r.baseQuoteId(), 0)));
        }));
    }

    @Override
    @Transactional(readOnly = true)
    public StatusCounts statusCounts(CurrentUser user, Criteria criteria) {
        Optional<UUID> own = portalCustomer(user);
        Map<QuoteStatus, Long> byStatus = new java.util.EnumMap<>(QuoteStatus.class);
        for (QuoteStatus status : QuoteStatus.values()) {
            byStatus.put(status, 0L);
        }
        long pending = 0;
        // Role screens Q-1: a caller who answers for no customer counts none, without a read - as the list lists none.
        List<QuoteSearch.StatusCount> counts = criteria.reachesNoCustomer() ? List.of()
                : search.statusCounts(searchCriteria(own, criteria, clock.instant()));
        for (QuoteSearch.StatusCount count : counts) {
            // Each stored status read as list() reads its rows: a SENT quote past its validity is EXPIRED, and to the
            // customer a revision Sales are writing after sending it is the quote they asked to change.
            switch (count.status()) {
                case SENT -> {
                    byStatus.merge(QuoteStatus.SENT, count.total() - count.pastValidity(), Long::sum);
                    byStatus.merge(QuoteStatus.EXPIRED, count.pastValidity(), Long::sum);
                }
                case DRAFT -> {
                    long revising = own.isPresent() ? count.sent() : 0;
                    byStatus.merge(QuoteStatus.DRAFT, count.total() - revising, Long::sum);
                    byStatus.merge(QuoteStatus.CHANGES_REQUESTED, revising, Long::sum);
                }
                default -> byStatus.merge(count.status(), count.total(), Long::sum);
            }
            pending += count.priceReviewPending();
        }
        long total = byStatus.values().stream().mapToLong(Long::longValue).sum();
        return new StatusCounts(java.util.Collections.unmodifiableMap(byStatus), total, own.isEmpty() ? pending : 0);
    }

    /**
     * What {@link #list} and {@link #statusCounts} search, from one place so a tab's count is the length of the list it
     * opens. A portal user is held to their own customer's quotes, as they were ever shown them.
     */
    private static QuoteSearch.Criteria searchCriteria(Optional<UUID> own, Criteria criteria, Instant now) {
        // The customer meets a revision being written as the quote they asked to change (Quote#revisingSentQuote):
        // listed under CHANGES_REQUESTED, at the revision they were last sent. Only sent quotes reach them, so a first
        // draft is not added by asking for CHANGES_REQUESTED.
        List<QuoteStatus> statuses = criteria.statuses();
        if (own.isPresent() && statuses != null && statuses.contains(QuoteStatus.CHANGES_REQUESTED)
                && !statuses.contains(QuoteStatus.DRAFT)) {
            statuses = new ArrayList<>(statuses);
            statuses.add(QuoteStatus.DRAFT);
        }
        return new QuoteSearch.Criteria(own.orElse(criteria.customerId()), statuses, criteria.search(), own.isPresent(),
                now, own.isEmpty() && criteria.priceReviewPendingOnly(), criteria.responsibleCustomers(),
                validUntilBefore(criteria.validUntilTo()), criteria.projectId(), criteria.legacyOnly());
    }

    /**
     * {@code validUntil <= validUntilTo} for a day: a quote valid until any moment of that business day or earlier, so
     * the bound is the start of the next day in Vietnam, exclusive. Null for no bound.
     */
    private static Instant validUntilBefore(LocalDate validUntilTo) {
        return validUntilTo == null ? null
                : validUntilTo.plusDays(1).atStartOfDay(com.stockflow.common.domain.BusinessCalendar.ZONE).toInstant();
    }

    /** What a list row shows of its offer (R5-2). */
    private record RowSummary(BigDecimal total, int lineCount, String firstItemName) {
    }

    /**
     * The total, line count and first item of each row's offer - the offer {@link #view} shows the same reader, added up
     * by the same {@link #totals}, so a row never disagrees with the quote it opens. A fixed number of statements for
     * the page, as {@code lastSentValidUntil}: the quotes with their lines, the histories of the customer's rows that
     * may show an offer as sent rather than the stored one, and the designs of the first lines. Read row by row it was
     * a quote load and a history query per row (BE-10).
     */
    private Map<UUID, RowSummary> summaries(List<QuoteSearch.Row> rows, boolean forCustomer) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        List<Quote> loaded = quotes.findAllById(rows.stream().map(QuoteSearch.Row::id).toList());
        // Only a revision being written or a quote cancelled after it was sent may show the customer the offer as sent.
        List<UUID> maySendOffer = !forCustomer ? List.of() : loaded.stream()
                .filter(q -> q.sentAt() != null
                        && (q.status() == QuoteStatus.DRAFT || q.status() == QuoteStatus.CANCELLED))
                .map(Quote::id).toList();
        Map<UUID, List<QuoteSearch.Transition>> histories = maySendOffer.isEmpty() ? Map.of()
                : search.histories(maySendOffer);
        Map<UUID, Quote.Offer> offers = new LinkedHashMap<>();
        Map<UUID, QuoteLine> firstLines = new LinkedHashMap<>();
        for (Quote quote : loaded) {
            Quote.Offer offer = shown(quote, histories.getOrDefault(quote.id(), List.of()), forCustomer).offer();
            offers.put(quote.id(), offer);
            offer.lines().stream().min(java.util.Comparator.comparingInt(QuoteLine::lineNo))
                    .ifPresent(line -> firstLines.put(quote.id(), line));
        }
        List<String> firstSkus = firstLines.values().stream().filter(line -> !line.legacy())
                .map(line -> line.sku().code()).distinct().toList();
        Map<String, com.stockflow.design.api.SkuDesign> designs = firstSkus.isEmpty() ? Map.of()
                : skuDesigns.ofSkus(firstSkus);
        // G3: a first line made to no design is named by its product and variant, not its SKU code.
        Map<String, LineNames.Names> names = lineNames.of(firstLines.values().stream().map(line -> line.sku().code())
                .toList());
        Map<UUID, RowSummary> summaries = new java.util.HashMap<>();
        for (Quote quote : loaded) {
            Quote.Offer offer = offers.get(quote.id());
            OfferTotals totals = totals(quote, offer);
            QuoteLine first = firstLines.get(quote.id());
            com.stockflow.design.api.SkuDesign design = first == null || first.legacy() ? null
                    : designs.get(first.sku().code());
            summaries.put(quote.id(), new RowSummary(
                    totals.accepted() != null ? totals.accepted().total() : totals.proposed().total(),
                    offer.lines().size(),
                    first == null ? null : design != null && design.name() != null ? design.name()
                            : itemName(names, first.sku().code())));
        }
        return summaries;
    }

    /** What a row calls a line made to no design: "product (variant)" when known, else the SKU code. */
    static String itemName(Map<String, LineNames.Names> names, String sku) {
        String label = LineNames.of(names, sku).label();
        return label != null ? label : sku;
    }

    @Override
    @Transactional(readOnly = true)
    public QuoteView get(CurrentUser user, UUID quoteId) {
        Quote quote = quotes.findById(quoteId).orElseThrow(() -> new NotFoundException("quote", quoteId));
        requireVisible(user, quote);
        return view(quote, portalCustomer(user).isPresent());
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView edit(CurrentUser user, UUID quoteId, long version, Draft draft) {
        return editAs(user, quoteId, version, null, draft);
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView edit(CurrentUser user, UUID quoteId, long version, UUID projectId, Draft draft) {
        return editAs(user, quoteId, version, projectId, draft);
    }

    private QuoteView editAs(CurrentUser user, UUID quoteId, long version, UUID projectId, Draft draft) {
        events.publishEvent(new QuoteDraftEdited(quoteId)); // SOAT-CODE-3 #2: delivered only if the edit commits
        return backOffice(user, quoteId, version, quote -> {
            // Flow audit 2026-12-03 §2.3: a project is bound to a legacy draft once; another one is QUOTE_PROJECT_FIXED.
            if (projectId != null && quote.projectId() == null) {
                requireProjectOf(quote.customerId(), projectId);
            }
            if (projectId != null) {
                quote.bindProject(projectId);
            }
            if (quote.isSupplement()) {
                reviseSupplement(quote, draft);   // flow audit 2026-12-03 §6.3
                return;
            }
            Quote.Offer offer = offer(quote.customerId(), quote.projectId(), draft,
                    PlateFeeScope.editing(quote.offer(), null, false), requestOf(quote));
            requireActiveSkus(quote.quoteNumber(), offer);
            quote.revise(offer);
        }, null);
    }

    /** The pricing request {@code quote} was drawn from; null for a quote of before. */
    private com.stockflow.order.internal.domain.PricingRequest requestOf(Quote quote) {
        return quote.pricingRequestId() == null ? null
                : pricingRequests.findById(quote.pricingRequestId()).orElseThrow();
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView send(CurrentUser user, UUID quoteId, long version) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = lock(user, quoteId, version);
        ownership.requireMayActFor(user, quote.customerId());
        if (quote.isSupplement()) {
            // §6.3: a supplement changes something, of an order that can still be amended.
            com.stockflow.order.internal.domain.SupplementRules.requireChanges(quote.quoteNumber(),
                    quote.offer().lines(), quote.removals());
            requireAmendable(quote);
        }
        requireNoMergeAskWaiting(quote, false);
        requireCustomerSkus(quote, "sent");
        requireNewWorkFor(quote.customerId());
        requireActiveSkus(quote.quoteNumber(), quote.offer());
        Map<String, PlateFeeRule.Verdict> plateVerdicts = requirePlateFees(quote);
        // SOAT-CODE-8 #2: a plate fee left as prefilled takes the plates' cost of now; a typed one is judged against it.
        quote.followPlateCosts(plateFloors(plateVerdicts));
        // B2.3 (BR-Q15): a break with no cost to price it from may be drafted, never sent - told before the "not priced"
        // of the freight check, which would hide why the line has no price.
        QuoteFloorCheck.Result check = floorCheck(quote.pricingRequestId(), quote.offer());
        requirePricingReady(quote, check, plateVerdicts);
        // D9: a quote that could not be sent does not reach the Sales Manager either.
        requireRequestReady(quote, clock.instant());
        Instant now = clock.instant();
        // KE-HOACH 3.7: the bands it is sent with are written while it is still a draft - the freeze trigger refuses
        // them on a quote that is not - and flushed before the status moves, since Hibernate writes the quote's row
        // before it recreates the tiers.
        quote.takeBands(check.snapshots(now));
        // B2.5 (THIET-KE c.13): each plate fee with the set it is charged for, its cause and cost - the same moment.
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> charges =
                plateCharges(quote.offer(), plateVerdicts);
        quote.takePlateCharges(charges);
        quotes.save(quote);
        // BR-Q11: a break below its floor (or its cost) waits for the Sales Manager instead; so does a plate fee below
        // the plates' cost (KE-HOACH 3.11.5: a waiver is a price below the floor).
        List<com.stockflow.order.internal.domain.QuoteFee> platesBelow = quote.offer().fees().stream()
                .filter(com.stockflow.order.internal.domain.QuoteFee::belowPlateFloor).toList();
        if (check.needsApproval() || !platesBelow.isEmpty()) {
            quote.submitForPriceReview(user.userId(), now);
            quotes.save(quote);
            List<QuotePriceReviews.Line> reviewed = measuredLines(quote.offer(), check, charges, now);
            QuotePriceReviews.Review review = priceReviews.open(quote.id(), quote.revision(), reviewed,
                    user.userId(), now, priceReviewDue(now));
            java.util.Set<Integer> waitingLines = new java.util.TreeSet<>();
            check.tiers().stream().filter(QuoteFloorCheck.TierCheck::needsApproval)
                    .forEach(t -> waitingLines.add(t.lineNo()));
            platesBelow.forEach(fee -> quote.offer().lines().stream()
                    .filter(line -> line.sku().equals(fee.sku())).findFirst()
                    .ifPresent(line -> waitingLines.add(line.lineNo())));
            events.publishEvent(new QuotePriceReviewRequested(quote.id(), quote.quoteNumber(), quote.revision(),
                    review.id(), user.userId(), waitingLines.size()));
            log.info("Quote {} revision {} waits for its prices to be approved", quote.quoteNumber(), quote.revision());
            return view(quote);
        }
        QuoteStatus from = quote.status();
        quote.send(user.userId(), now);
        quotes.save(quote);
        transition(quote,quote.revision(), from, QuoteStatus.SENT, null, offerJson(quote),
                quote.sentAt(), user.userId());
        log.info("Quote {} revision {} sent", quote.quoteNumber(), quote.revision());
        return view(quote);
    }

    /**
     * 14 BR-10: checked again as a send is - the customer still active, every SKU still the customer's and quotable, the
     * plate fees right, the validity still ahead, no merge ask of the customer waiting (owner decision 2026-12-04, Q7) -
     * since any of it may have changed while the quote waited; then sent, as the Sales account that asked.
     *
     * <p>Owner decision D1 (QUYET-DINH-16-12): the prices are judged on the costs of the approval day. Under the quote's
     * row lock, every break is measured again against the cost sheets read under their own locks
     * ({@link MarginPolicyReader#bandsOfRequestUnderLock}: quote, then its pricing request) and the policy in force,
     * every plate fee against its plate set now - one measurement, the one {@link #priceReviewMargins} shows. A break
     * with no cost any more refuses the approval ({@code QUOTE_PRICING_NOT_READY}) and the review keeps waiting; one now
     * below its cost needs the reason ({@code QUOTE_BELOW_COST_REASON_REQUIRED}) whatever was submitted; nothing below
     * its floor any more is approved and sent all the same. What was measured is frozen on the quote and kept as the
     * review's APPROVED stage; the submission stays as it was. Every write is in this one transaction, so a refusal
     * after one of them (the validity passed while it waited) leaves nothing written.</p>
     */
    @Override
    @Auditable(action = AuditAction.APPROVE, resourceType = "quote-price", resourceId = "#quoteId")
    public QuoteView approvePrice(CurrentUser user, UUID quoteId, long version, String note, boolean noteToSales) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = lock(user, quoteId, version);
        QuotePriceReviews.Review review = waitingReview(quote);
        requireOtherThanSubmitter(quote, review, user);
        String text = note == null || note.isBlank() ? null : note.strip();
        if (text != null && text.length() > Quote.MAX_CANCELLATION_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A note is at most "
                    + Quote.MAX_CANCELLATION_REASON + " characters")
                    .localized("refusal.quote.priceReviewNoteTooLong", Quote.MAX_CANCELLATION_REASON);
        }
        // Owner decision 2026-12-04 (Q7): approving sends the quote; not without the goods a waiting merge ask adds.
        requireNoMergeAskWaiting(quote, true);
        requireCustomerSkus(quote, "sent");
        requireNewWorkFor(quote.customerId());
        requireActiveSkus(quote.quoteNumber(), quote.offer());
        // SOAT-CODE-12 F4 (C5): the plate fees follow the makings still to charge - a prefilled fee their cost, a typed
        // fee kept and judged against them; a fee with no making left, or a making now owed with no fee, is refused:
        // the manager returns the quote to Sales.
        quote.followPlateFeesAtApproval(plateFloors(plateVerdicts(quote)));
        Map<String, PlateFeeRule.Verdict> plateVerdicts = requirePlateFees(quote, true);
        // D1: measured again, the sheets locked - a break whose cost lapsed or was replaced by none refuses it here.
        QuoteFloorCheck.Result check = floorCheck(quote.pricingRequestId(), quote.offer(), true);
        requirePricingReady(quote, check, plateVerdicts);
        Instant now = clock.instant();
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> charges =
                plateCharges(quote.offer(), plateVerdicts);
        com.stockflow.order.internal.domain.QuotePriceApproval approval =
                com.stockflow.order.internal.domain.QuotePriceApproval.of(
                        priceReviews.lines(review.id(), QuotePriceReviews.Stage.SUBMITTED),
                        measuredLines(quote.offer(), check, charges, now));
        // BR-Q15: a price under cost on the approval day is approved only with the reason written down - the same
        // column the database asks for (ck_quote_price_review_below_cost_reason), on the same figures.
        if (approval.belowCost() && text == null) {
            throw new BusinessException(ErrorCode.QUOTE_BELOW_COST_REASON_REQUIRED,
                    "Quote %s has a price below cost: approving it needs a note saying why".formatted(
                            quote.quoteNumber()),
                    List.of(FieldError.localized("note", "Say why a price below cost is approved",
                            "QUOTE_BELOW_COST_REASON_REQUIRED", "refusal.quote.belowCostReasonRequired")), Map.of(),
                    "refusal.quote.belowCostReasonRequired");
        }
        requireRequestReady(quote, now);
        // The bands of now are written while the quote is still a draft - the freeze triggers refuse them on a quote
        // that is not - and flushed before the status moves (Hibernate writes the quote's row before its tiers).
        quote.retakeBands(check.snapshots(now), charges);
        quotes.save(quote);
        // The review is approved next: sending checks that an approved review of this revision stands behind every
        // break below its floor, with the very figures frozen on the quote (ordering.quote_send_ready).
        priceReviews.approve(review.id(), approval.lines(), user.userId(), now, text, noteToSales && text != null);
        quote.approvePrice(review.submittedBy(), now);
        quotes.save(quote);
        // The history row names the approver; the move is told as the Sales account's, who sent it for approval and
        // follows it with the customer - the chat card goes out in their name (sentBy), not the approver's.
        quotes.recordTransition(quote.id(), quote.revision(), QuoteStatus.DRAFT, QuoteStatus.SENT, null,
                offerJson(quote), now, user.userId());
        events.publishEvent(new com.stockflow.contracts.QuoteStatusChanged(quote.id(), quote.quoteNumber(),
                quote.customerId(), quote.revision(), QuoteStatus.DRAFT.name(), QuoteStatus.SENT.name(),
                review.submittedBy(), now));
        // Sales read the approver's note only when the approver chose to show it (KE-HOACH 3.8).
        events.publishEvent(new QuotePriceReviewDecided(quote.id(), quote.quoteNumber(), quote.revision(), review.id(),
                QuotePriceReviews.Outcome.APPROVED.name(), review.submittedBy(), user.userId(),
                noteToSales ? text : null));
        log.info("Quote {} revision {}: prices approved on the costs of {}, sent", quote.quoteNumber(),
                quote.revision(), today());
        return view(quote);
    }

    /**
     * The figures of the quote's latest review for the Sales Manager (KE-HOACH 3.8). While it waits, those of now -
     * measured exactly as {@link #approvePrice} would measure them (D1), so what the approver reads is what approving
     * freezes - beside those submitted; while a break has no cost to measure it by, the submission's, {@code ready}
     * false (approving would be refused). Once approved, the figures it was approved on; rejected or withdrawn, the
     * submission's.
     */
    @Override
    public PriceReviewMargins priceReviewMargins(CurrentUser user, UUID quoteId) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = quotes.findById(quoteId).orElseThrow(() -> new NotFoundException("quote", quoteId));
        requireVisible(user, quote);
        QuotePriceReviews.Review review = priceReviews.latest(quote.id()).orElseThrow(() -> new BusinessException(
                ErrorCode.QUOTE_PRICE_REVIEW_NOT_PENDING,
                "Quote %s was never sent for its prices to be approved".formatted(quote.quoteNumber()))
                .localized("refusal.quote.priceReviewNotPending", quote.quoteNumber()));
        List<QuotePriceReviews.Line> submitted = priceReviews.lines(review.id(), QuotePriceReviews.Stage.SUBMITTED);
        List<QuotePriceReviews.Line> shown = submitted;
        String figuresAt = "SUBMISSION";
        boolean ready = true;
        // SOAT-CODE-13 N3: the makings each plate fee charges - those the quote holds (as submitted, or as approved),
        // and while it waits those of now, beside whether they changed since the submission.
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> chargesNow = null;
        if (review.outcome() == QuotePriceReviews.Outcome.PENDING) {
            Map<String, PlateFeeRule.Verdict> verdicts = plateVerdicts(quote);
            QuoteFloorCheck.Result check = floorCheck(quote.pricingRequestId(), quote.offer(), false);
            Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> charges =
                    plateCharges(quote.offer(), verdicts);
            List<QuotePriceReviews.Line> now = check.notReady().isEmpty()
                    && verdicts.values().stream().noneMatch(PlateFeeRule.Verdict::notReady)
                    ? measuredLines(quote.offer(), check, charges, clock.instant())
                    : null;
            if (now != null && com.stockflow.order.internal.domain.QuotePriceApproval.sameBreaks(submitted, now)) {
                shown = now;
                figuresAt = "NOW";
                chargesNow = charges;
            } else {
                ready = false;
            }
        } else if (review.outcome() == QuotePriceReviews.Outcome.APPROVED) {
            shown = priceReviews.lines(review.id(), QuotePriceReviews.Stage.APPROVED);
            figuresAt = "APPROVAL";
        }
        Map<com.stockflow.order.internal.domain.QuotePriceApproval.Key, QuotePriceReviews.Line> before =
                new java.util.HashMap<>();
        submitted.forEach(line -> before.put(com.stockflow.order.internal.domain.QuotePriceApproval.Key.of(line), line));
        List<MarginLine> rows = shown.stream().filter(line -> line.kind() == QuotePriceReviews.Kind.GOODS).map(line -> {
            QuotePriceReviews.Line was = before.get(com.stockflow.order.internal.domain.QuotePriceApproval.Key.of(line));
            BigDecimal margin = line.price().subtract(line.unitCost());
            return new MarginLine(line.lineNo(), line.sku(), line.minCartons(), line.price(), line.unitCost(),
                    line.floorPrice(), line.suggestedPrice(), line.pair().minPercent(), line.pair().targetPercent(),
                    line.bandLayer().name(),
                    line.price().signum() == 0 ? null : margin.multiply(BigDecimal.valueOf(100))
                            .divide(line.price(), 2, java.math.RoundingMode.HALF_UP),
                    margin, line.zone().name(), was == null ? null : was.unitCost(),
                    was == null ? null : was.floorPrice(), was == null ? null : was.zone().name());
        }).toList();
        Map<String, com.stockflow.order.internal.domain.QuoteFee> feeBySku = new java.util.HashMap<>();
        quote.offer().fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).forEach(fee -> feeBySku.put(fee.sku().code(), fee));
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> measuredNow = chargesNow;
        Map<UUID, List<PlateWork.Making>> makingsByFee = plateWorks.charged(measuredNow != null ? measuredNow
                : heldCharges(quote.offer()));
        List<PlateFeeMargin> plateFees = shown.stream()
                .filter(line -> line.kind() == QuotePriceReviews.Kind.PLATE_FEE).map(line -> {
                    QuotePriceReviews.Line was = before.get(
                            com.stockflow.order.internal.domain.QuotePriceApproval.Key.of(line));
                    com.stockflow.order.internal.domain.QuoteFee fee = feeBySku.get(line.sku());
                    List<com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making> held =
                            fee == null || fee.plate() == null ? List.of() : fee.plate().makings();
                    Boolean changed = null;
                    if (measuredNow != null) {
                        com.stockflow.order.internal.domain.QuoteFee.PlateCharge now =
                                fee == null ? null : measuredNow.get(fee.id());
                        changed = !sameMakings(held, now == null ? List.of() : now.makings());
                    }
                    List<PlateWork.Making> shownMakings = fee == null ? List.of()
                            : makingsByFee.getOrDefault(fee.id(), List.of());
                    return new PlateFeeMargin(line.lineNo(), line.sku(), line.price(), line.unitCost(),
                            line.zone().name(), was == null ? null : was.unitCost(),
                            was == null ? null : was.zone().name(), shownMakings.stream()
                            .map(m -> new PlateMakingMargin(m.plateSetId(), m.cause(), m.amount(),
                                    m.plateCount(), m.unitPrice())).toList(),
                            changed);
                }).toList();
        boolean belowCost = shown.stream().anyMatch(QuotePriceReviews.Line::belowCost);
        return new PriceReviewMargins(quote.id(), review.id(), review.revision(), review.outcome().name(), figuresAt,
                ready, belowCost, review.dueAt(), rows, plateFees);
    }

    /** Whether two lists of makings name the same sets, causes and costs, in any order (SOAT-CODE-13 N3). */
    private static boolean sameMakings(List<com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making> a,
                                       List<com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making> b) {
        java.util.function.Function<com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making, String> key =
                m -> m.setId() + ":" + m.cause() + ":" + m.cost().stripTrailingZeros().toPlainString();
        return a.stream().map(key).sorted().toList().equals(b.stream().map(key).sorted().toList());
    }

    @Override
    @Auditable(action = AuditAction.REJECT, resourceType = "quote-price", resourceId = "#quoteId")
    public QuoteView rejectPrice(CurrentUser user, UUID quoteId, long version, String reason) {
        ScopeGuards.requireBackOffice(user);
        String text = reason == null ? "" : reason.strip();
        if (text.isEmpty() || text.length() > Quote.MAX_CANCELLATION_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Rejecting the prices must say why, in at most "
                    + Quote.MAX_CANCELLATION_REASON + " characters")
                    .localized("refusal.quote.priceRejectionReasonRequired", Quote.MAX_CANCELLATION_REASON);
        }
        Quote quote = lock(user, quoteId, version);
        QuotePriceReviews.Review review = waitingReview(quote);
        requireOtherThanSubmitter(quote, review, user);
        Instant now = clock.instant();
        quote.rejectPrice();
        quotes.save(quote);
        priceReviews.close(review.id(), QuotePriceReviews.Outcome.REJECTED, user.userId(), now, text);
        events.publishEvent(new QuotePriceReviewDecided(quote.id(), quote.quoteNumber(), quote.revision(), review.id(),
                QuotePriceReviews.Outcome.REJECTED.name(), review.submittedBy(), user.userId(), text));
        log.info("Quote {} revision {}: prices rejected", quote.quoteNumber(), quote.revision());
        return view(quote);
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote-price", resourceId = "#quoteId")
    public QuoteView withdrawPriceReview(CurrentUser user, UUID quoteId, long version) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = lock(user, quoteId, version);
        // 14 BR-25: a salesperson who lost the customer no longer withdraws what they sent for approval.
        ownership.requireMayActFor(user, quote.customerId());
        QuotePriceReviews.Review review = waitingReview(quote);
        quote.withdrawPriceReview();
        quotes.save(quote);
        priceReviews.close(review.id(), QuotePriceReviews.Outcome.WITHDRAWN, user.userId(), clock.instant(), null);
        log.info("Quote {} revision {}: price approval withdrawn", quote.quoteNumber(), quote.revision());
        return view(quote);
    }

    /** The quote's review still waiting; refused when it waits for nothing (14 BR-10). */
    private QuotePriceReviews.Review waitingReview(Quote quote) {
        if (!quote.priceReviewPending()) {
            throw new BusinessException(ErrorCode.QUOTE_PRICE_REVIEW_NOT_PENDING,
                    "Quote %s is not waiting for its prices to be approved".formatted(quote.quoteNumber()))
                    .localized("refusal.quote.priceReviewNotPending", quote.quoteNumber());
        }
        return priceReviews.pending(quote.id()).orElseThrow(() -> new IllegalStateException(
                "Quote " + quote.quoteNumber() + " waits for approval with no review open"));
    }

    /** 14 BR-10, as a product approval (01 §2): whoever asked does not decide. */
    private static void requireOtherThanSubmitter(Quote quote, QuotePriceReviews.Review review, CurrentUser user) {
        if (review.submittedBy().equals(user.userId())) {
            throw new BusinessException(ErrorCode.QUOTE_PRICE_REVIEW_SELF, ("Quote %s was sent for approval by you: "
                    + "someone else approves or rejects its prices").formatted(quote.quoteNumber()))
                    .localized("refusal.quote.priceReviewSelf", quote.quoteNumber());
        }
    }

    @Override
    @Auditable(action = AuditAction.APPROVE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView accept(CurrentUser user, UUID quoteId, Acceptance acceptance) {
        requireCustomerAnswer(user);
        Quote answered = lockVisible(user, quoteId);
        if (answered.isSupplement() && answered.status() == QuoteStatus.CONVERTED
                && user.userId().equals(answered.respondedBy())) {
            return view(answered, true);   // §6.4: applied already - a retry is answered, not repeated
        }
        Quote quote = lockToAnswer(user, quoteId, acceptance.version());
        Instant now = clock.instant();
        requireNewWorkFor(quote.customerId());
        if (quote.statusAt(now) == QuoteStatus.EXPIRED) {
            throw new BusinessException(ErrorCode.QUOTE_EXPIRED, "Quote " + quote.quoteNumber() + " has expired")
                    .localized("refusal.quote.expired", quote.quoteNumber(),
                            Quote.VALID_UNTIL.format(quote.offer().validUntil()));
        }
        requireCustomerSkus(quote, "accepted");
        // NEW-FE-2: the customer reads this one - they ask Sales to revise the quote, they do not revise it.
        requireActiveSkus(quote.quoteNumber(), quote.offer(), "ask Sales to revise the quote",
                "refusal.quote.skuInactive.accept");
        QuoteStatus from = quote.status();
        quote.accept(acceptance.cartons(), user.userId(), now);
        quotes.save(quote);
        transition(quote,quote.revision(), from, QuoteStatus.ACCEPTED, null, null, now,
                user.userId());
        if (quote.isSupplement()) {
            // §6.4: applied to its order in this transaction - the order, its contract and the supplement move together,
            // or none of them does.
            String orderNumber = supplementApplication.getObject().apply(quote, user.userId(), now);
            quote.convert(quote.supplement().amendsOrderId(), now);
            quotes.save(quote);
            transition(quote, quote.revision(), QuoteStatus.ACCEPTED, QuoteStatus.CONVERTED, orderNumber, null, now,
                    user.userId());
            log.info("Supplementary quote {} applied to order {}", quote.quoteNumber(), orderNumber);
        }
        notifySales(quote, CustomerActedOnQuote.Action.ACCEPTED, quote.sentBy(), now);
        log.info("Quote {} accepted", quote.quoteNumber());
        return view(quote, true);   // answered by the customer: what they see of it, as GET shows them
    }

    @Override
    @Auditable(action = AuditAction.REJECT, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView requestChanges(CurrentUser user, UUID quoteId, long version, String feedback) {
        requireCustomerAnswer(user);
        Quote quote = lockToAnswer(user, quoteId, version);
        QuoteStatus from = quote.status();
        quote.requestChanges(feedback, user.userId(), clock.instant());
        quotes.save(quote);
        transition(quote,quote.revision(), from, QuoteStatus.CHANGES_REQUESTED,
                quote.customerFeedback(), null, quote.respondedAt(), user.userId());
        // The feedback stays on the quote: the event carries facts, not what the customer typed (B-4).
        notifySales(quote, CustomerActedOnQuote.Action.CHANGES_REQUESTED, quote.sentBy(),
                quote.respondedAt());
        return view(quote, true);   // answered by the customer: what they see of it, as GET shows them
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView reopen(CurrentUser user, UUID quoteId, long version) {
        return backOffice(user, quoteId, version, Quote::reopen, null);
    }

    /**
     * SENT → DRAFT (flow audit 2026-12-03 §5, decision Q4): Sales take a sent quote back to change it. Locks the one
     * quote row (L5) and nothing else; the reason is the history row's, which the customer reads, and the shipping estimate
     * kept for the sent revision stays (the next send keeps a new one).
     */
    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView withdraw(CurrentUser user, UUID quoteId, long version, String reason) {
        return backOffice(user, quoteId, version, quote -> quote.withdraw(reason, clock.instant()),
                reason == null ? null : reason.strip());
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView cancel(CurrentUser user, UUID quoteId, long version, String reason) {
        return backOffice(user, quoteId, version, quote -> {
            // A legacy quote is never converted (QD-16): accepted, it is cancelled for that alone.
            if (quote.status() == QuoteStatus.ACCEPTED && !quote.offer().legacy() && customerActive(quote)) {
                requireAStoppedSku(quote);
            }
            Optional<QuotePriceReviews.Review> waiting = quote.priceReviewPending()
                    ? priceReviews.pending(quote.id()) : Optional.empty();
            quote.cancel(reason);
            // 14 BR-10: cancelled while it waited, its review is withdrawn with the cancellation's reason.
            waiting.ifPresent(review -> priceReviews.close(review.id(), QuotePriceReviews.Outcome.WITHDRAWN,
                    user.userId(), clock.instant(), quote.cancellationReason()));
            giveRequestBack(quote);
        }, reason);
    }

    /**
     * §1.5 (lock order: quote, then request): a quote cancelled before it was ever sent gives its pricing request back -
     * QUOTED to COSTED - so Sales may draw another from it ({@code uk_quote_pricing_request_live} lets them). A quote
     * once sent keeps it; so does a request since superseded or cancelled.
     */
    private void giveRequestBack(Quote quote) {
        if (quote.sentAt() != null || quote.pricingRequestId() == null) {
            return;
        }
        pricingRequests.findForUpdate(quote.pricingRequestId())
                .filter(request -> request.status() == com.stockflow.order.internal.domain.PricingRequestStatus.QUOTED)
                .ifPresent(request -> {
                    request.quoteWithdrawnUnsent();
                    pricingRequests.save(request);
                });
    }

    /**
     * LC-2 (QD10): a customer no longer ACTIVE gets no new order, so an accepted quote of theirs can never be converted:
     * Sales cancels it, with its reason, whatever its SKUs.
     */
    private boolean customerActive(Quote quote) {
        return customers.findById(quote.customerId()).map(customer -> "ACTIVE".equals(customer.status()))
                .orElse(false);
    }

    /**
     * Decision 2026-10-17: an accepted quote becomes its order; Sales cancels it - with its reason, kept in the
     * history - only when a SKU on it is no longer active, so it can never be converted, and sends a new quote with an
     * active SKU if the customer still wants the goods. Held under the product lock until the cancel commits, like
     * every SKU check of a quote, so a SKU resumed meanwhile is converted instead.
     */
    private void requireAStoppedSku(Quote quote) {
        Map<String, Purchasability> verdicts = products.lockedPurchasability(
                quote.offer().lines().stream().map(line -> line.sku().code()).toList());
        boolean stopped = quote.offer().lines().stream().map(line -> verdicts.get(
                line.sku().code().toUpperCase(java.util.Locale.ROOT))).anyMatch(v -> v != null && !v.isPurchasable());
        if (!stopped) {
            throw new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION,
                    "Quote %s is accepted and every SKU on it is active: convert it into its order".formatted(
                            quote.quoteNumber())).localized("refusal.quote.acceptedAllActive", quote.quoteNumber());
        }
    }

    @Override
    @Auditable(action = AuditAction.CREATE, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView convert(CurrentUser user, UUID quoteId, Conversion conversion) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = quotes.findByIdForUpdate(Objects.requireNonNull(quoteId, "quoteId"))
                .orElseThrow(() -> new NotFoundException("quote", quoteId));
        if (quote.isSupplement()) {
            throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_NOT_CONVERTIBLE, ("Quote %s is a supplementary quote: "
                    + "it is applied to its order when the customer accepts it").formatted(quote.quoteNumber()))
                    .localized("refusal.quote.supplementNotConvertible", quote.quoteNumber());
        }
        if (quote.status() == QuoteStatus.CONVERTED) {
            return view(quote);   // the one order already exists: a retry is answered, not repeated
        }
        requireVersion(quote, conversion.version());
        if (quote.status() != QuoteStatus.ACCEPTED) {
            throw new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION,
                    "Quote %s is %s; only an accepted quote becomes an order".formatted(quote.quoteNumber(),
                            quote.status())).localized("refusal.quote.convertNotAccepted", quote.quoteNumber(),
                            quote.status());
        }
        requireCustomerSkus(quote, "converted");
        requireActiveSkus(quote.quoteNumber(), quote.offer(), "cancel the quote with its reason and send a new one with "
                + "an active SKU", "refusal.quote.skuInactive.cancel");
        // VC-8: the order goes where the customer accepted - the quote's address, never a default one. Only a quote
        // sent before it had an address names the order's shipping address by hand.
        com.stockflow.order.internal.domain.QuoteDeliveryAddress agreed = quote.offer().deliveryAddress();
        UUID shippingAddressId = conversion.shippingAddressId();
        PlaceOrderCommand.AgreedAddress agreedAddress = null;
        if (agreed != null) {
            if (shippingAddressId != null && !shippingAddressId.equals(agreed.addressId())) {
                throw new BusinessException(ErrorCode.QUOTE_DELIVERY_ADDRESS_FIXED, ("Quote %s is delivered to the "
                        + "address the customer accepted; change it once the order exists").formatted(
                        quote.quoteNumber()), List.of(FieldError.localized("shippingAddressId",
                        "absent, or the quote's delivery address", null, "refusal.quote.deliveryAddressFixed.field")))
                        .localized("refusal.quote.deliveryAddressFixed", quote.quoteNumber());
            }
            agreedAddress = new PlaceOrderCommand.AgreedAddress(agreed.recipientName(), agreed.phone(), agreed.line1(),
                    agreed.line2(), agreed.wardCode(), agreed.wardName(), agreed.provinceCode(), agreed.provinceName(),
                    agreed.countryCode(), agreed.postalCode(), agreed.geo());
            shippingAddressId = null;
        } else if (shippingAddressId == null) {
            throw new BusinessException(ErrorCode.QUOTE_CONVERSION_ADDRESS_REQUIRED, ("Quote %s has no delivery "
                    + "address: choose the customer's shipping address for the order").formatted(quote.quoteNumber()),
                    List.of(FieldError.localized("shippingAddressId", "required for a quote without a delivery "
                            + "address", null, "refusal.quote.conversionAddressRequired.field")))
                    .localized("refusal.quote.conversionAddressRequired", quote.quoteNumber());
        }
        // The order lines are what was accepted: the pieces, the price of one, and the cartons they were ordered in
        // (14 §4.2 step 7, BR-08). The SKU is the design (12 §4.5), so no design snapshot travels with the line.
        List<PlaceOrderCommand.Line> lines = quote.offer().lines().stream()
                .map(line -> new PlaceOrderCommand.Line(line.sku(), line.acceptedUnits(), line.acceptedUnitPrice(),
                        null, quote.offer().requestedDeliveryDate(), new PlaceOrderCommand.Carton(
                                line.uomConversionId(), line.acceptedQuantity(), line.unitsPerCarton(),
                                splitOfAccepted(line), line.shippingSurchargePerCarton(),
                                com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge()),
                                com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge())),
                        line.taxRate(), line.pricingRequestLineId()))
                .toList();
        // 4B-3: the fee lines and every rate as the quote fixed them (14 BR-06, BR-21).
        List<PlaceOrderCommand.Fee> fees = quote.offer().fees().stream()
                .map(fee -> new PlaceOrderCommand.Fee(fee.kind(), fee.sku(), fee.amount(), fee.taxRate()))
                .toList();
        OrderSummary order = quotedOrders.placeQuotedOrder(new PlaceOrderCommand(conversionRequestId(quote.id()),
                quote.customerId(), shippingAddressId, conversion.billingAddressId(), true, lines, fees,
                agreedAddress, quote.pricingRequestId()));
        Instant now = clock.instant();
        quote.convert(order.orderId(), now);
        quotes.save(quote);
        // B2.5 (KE-HOACH 3.11.5 "Đơn mang phí"): the order carries the fee of each making its plate fees charge -
        // recorded now, after the order, under the plate locks, so no two orders ever charge one making.
        recordPlateFees(quote, order.orderId(), user.userId());
        transition(quote,quote.revision(), QuoteStatus.ACCEPTED, QuoteStatus.CONVERTED,
                order.orderNumber(), null, now, user.userId());
        log.info("Quote {} converted into order {} ({})", quote.quoteNumber(), order.orderNumber(), order.status());
        return view(quote);
    }

    /** Locks the drafts in id order and nothing after them: the plate facts are read as they are, as at an edit. */
    @Override
    public int followPlateCosts(java.util.Collection<UUID> plateSetIds) {
        int moved = 0;
        for (UUID id : plates.draftQuotesPrintingWith(plateSetIds)) {
            Quote quote = quotes.findByIdForUpdate(id).orElse(null);
            if (quote == null || quote.status() != QuoteStatus.DRAFT || quote.priceReviewPending()) {
                continue;
            }
            Map<String, PlateFeeRule.Verdict> verdicts = plateVerdicts(quote);
            if (quote.takePlateCosts(plateFloors(verdicts), plateFeesToAdd(quote, verdicts))) {
                quotes.save(quote);
                quotes.touch(id, clock.instant());
                moved++;
            }
        }
        return moved;
    }

    /** A prefilled fee for each SKU whose plates {@code quote} must charge and has no fee line for, taxed as at an edit. */
    private List<com.stockflow.order.internal.domain.QuoteFee> plateFeesToAdd(
            Quote quote, Map<String, PlateFeeRule.Verdict> verdicts) {
        java.util.Set<String> charged = plateFeeSkus(quote.offer());
        List<PlateFeeRule.Verdict> missing = verdicts.values().stream()
                .filter(verdict -> verdict.required() && !charged.contains(verdict.sku())).toList();
        if (missing.isEmpty()) {
            return List.of();
        }
        String standard = com.stockflow.order.internal.domain.TaxRates.STANDARD;
        BigDecimal rate = taxRates.onDay(com.stockflow.order.internal.domain.QuoteTaxDay.of(requestOf(quote), today()))
                .get(standard);
        return missing.stream().map(verdict -> new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(),
                com.stockflow.order.api.FeeKind.PLATE_FEE, new Sku(verdict.sku()),
                new com.stockflow.common.domain.Money(verdict.prefill(), com.stockflow.common.domain.Money.VND),
                standard, rate, null, true)).toList();
    }

    @Override
    public int expireDue(int limit) {
        Instant now = clock.instant();
        int expired = 0;
        for (UUID id : quotes.sentAndExpiredBy(now, limit)) {
            Quote quote = quotes.findByIdForUpdate(id).orElse(null);
            if (quote != null && quote.expire(now)) {
                quotes.save(quote);
                transition(quote,quote.revision(), QuoteStatus.SENT, QuoteStatus.EXPIRED, null,
                        null, now, null);
                expired++;
            }
        }
        return expired;
    }

    /** Edit, reopen (a revision) and cancel: each a step 14 BR-25 keeps to whoever may act for the customer. */
    private QuoteView backOffice(CurrentUser user, UUID quoteId, long version, Consumer<Quote> change, String reason) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = lock(user, quoteId, version);
        ownership.requireMayActFor(user, quote.customerId());
        QuoteStatus from = quote.status();
        int revision = quote.revision();
        change.accept(quote);
        quotes.save(quote);
        if (quote.status() != from) {
            transition(quote,quote.revision(), from, quote.status(), reason, null, clock.instant(),
                    user.userId());
        }
        log.debug("Quote {} {} -> {} (revision {} -> {})", quote.quoteNumber(), from, quote.status(), revision,
                quote.revision());
        return view(quote);
    }

    private Quote lock(CurrentUser user, UUID quoteId, long version) {
        Quote quote = lockVisible(user, quoteId);
        requireVersion(quote, version);
        return quote;
    }

    /**
     * The customer's answer (accept, ask for changes) to a quote Sales cancelled meanwhile - a revision reopened and
     * dropped: told so, with Sales' reason, before the version - which the cancellation itself moved - so they read why
     * and not "changed since".
     */
    private Quote lockToAnswer(CurrentUser user, UUID quoteId, long version) {
        Quote quote = lockVisible(user, quoteId);
        if (quote.status() == QuoteStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION, "Quote %s was withdrawn: %s".formatted(
                    quote.quoteNumber(), quote.cancellationReason()))
                    .localized("refusal.quote.withdrawn", quote.quoteNumber(), quote.cancellationReason());
        }
        // Shown to the customer as the offer they asked to change (Quote#revisingSentQuote): nothing to answer until
        // the new revision is sent - said as such, before any check reads the draft's lines.
        if (quote.revisingSentQuote()) {
            throw new BusinessException(ErrorCode.QUOTE_BEING_REVISED, "Quote %s is being revised".formatted(
                    quote.quoteNumber())).localized("refusal.quote.beingRevised", quote.quoteNumber());
        }
        requireVersion(quote, version);
        return quote;
    }

    private Quote lockVisible(CurrentUser user, UUID quoteId) {
        Quote quote = quotes.findByIdForUpdate(Objects.requireNonNull(quoteId, "quoteId"))
                .orElseThrow(() -> new NotFoundException("quote", quoteId));
        requireVisible(user, quote);
        return quote;
    }

    private void requireVersion(Quote quote, long expected) {
        long current = search.findRow(quote.id()).orElseThrow().version();
        if (current != expected) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Quote %s changed since version %d (now %d)".formatted(quote.quoteNumber(), expected, current))
                    .localized("refusal.quote.changed", quote.quoteNumber());
        }
    }

    /**
     * A portal user sees only their own customer's quotes, and only once sent: another customer's quote and
     * Sales' working drafts answer 404, so neither is revealed.
     */
    private void requireVisible(CurrentUser user, Quote quote) {
        Optional<UUID> own = portalCustomer(user);
        if (own.isPresent() && (!own.get().equals(quote.customerId()) || !quote.seenByCustomer())) {
            throw new NotFoundException("quote", quote.id());
        }
    }

    /** The answer is the customer's own (03 §18 "Customer (portal)"); staff do not answer for them. */
    private void requireCustomerAnswer(CurrentUser user) {
        if (portalCustomer(user).isEmpty()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the customer answers their quote")
                    .localized("refusal.quote.customerAnswers");
        }
    }

    /** The customer a portal user acts for; empty for anyone holding a back-office role. */
    private Optional<UUID> portalCustomer(CurrentUser user) {
        Objects.requireNonNull(user, "user");
        if (!user.isPortalCustomer()) {
            return Optional.empty();
        }
        return Optional.of(customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND)).customerId());
    }

    /** BR-ORD-007: quotes go to ACTIVE B2B customers only. */
    private void requireNewWorkFor(UUID customerId) {
        String status = customers.findById(customerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND)).status();
        if (!"ACTIVE".equals(status)) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_ACTIVE,
                    "Customer " + customerId + " is " + status + "; quotes are for ACTIVE customers (BR-ORD-007)")
                    .localized("refusal.quote.customerNotActive", new com.stockflow.common.i18n.Label("CustomerStatus", status));
        }
    }

    /**
     * Every SKU on the offer is still ACTIVE - product APPROVED or PUBLISHED, variant ACTIVE - and stays so
     * until this step commits ({@link ProductService#lockedPurchasability}). One refusal names every line at
     * fault with why, on {@code lines[i].sku}, so the form can put it next to the SKU.
     */
    private void requireActiveSkus(String quoteNumber, Quote.Offer offer) {
        requireActiveSkus(quoteNumber, offer, "change it to an active SKU and send the quote again",
                "refusal.quote.skuInactive.revise");
    }

    /**
     * {@code next}: what the one refused does about it - Sales revises and sends again, or cancels an accepted quote;
     * the customer accepting asks Sales to revise it. {@code key} words the same for the reader.
     */
    private void requireActiveSkus(String quoteNumber, Quote.Offer offer, String next, String key) {
        List<QuoteLine> lines = offer.lines();
        Map<String, Purchasability> verdicts = products.lockedPurchasability(
                lines.stream().map(line -> line.sku().code()).toList());
        List<FieldError> errors = new ArrayList<>();
        List<String> named = new ArrayList<>();
        List<String> stopped = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            QuoteLine line = lines.get(i);
            String sku = line.sku().code();
            Purchasability verdict = verdicts.get(sku.toUpperCase(java.util.Locale.ROOT));
            if (verdict != null && !verdict.isPurchasable()) {
                errors.add(FieldError.localized("lines[" + i + "].sku",
                        "SKU %s on line %d is no longer active".formatted(sku, line.lineNo()), verdict.name(),
                        "refusal.quote.skuInactiveLine", sku, line.lineNo()));
                named.add("line %d (%s, %s)".formatted(line.lineNo(), sku, verdict));
                stopped.add(sku);
            }
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.SKU_NOT_SELLABLE, "%s holds a SKU that is no longer active: %s; "
                    .formatted(quoteNumber == null ? "The quote" : "Quote " + quoteNumber, String.join(", ", named))
                    + next, errors, Map.of(), key, quoteNumber == null ? "" : " " + quoteNumber,
                    String.join(", ", stopped));
        }
    }

    /**
     * Every measured break of {@code offer} against the costs and margin policy in force today (B2.3; ADR-0021) - one
     * picture of both, so two breaks of a quote are never measured against two policies.
     */
    private QuoteFloorCheck.Result floorCheck(UUID pricingRequestId, Quote.Offer offer) {
        return floorCheck(pricingRequestId, offer, false);
    }

    /**
     * {@link #floorCheck(UUID, Quote.Offer)}, {@code underLock}: the cost sheets read under their
     * {@code cost-sheet:<sku>} locks, for a decision that must stand on them until it commits (D1,
     * {@link #approvePrice}). The sheets are those of the quote's pricing request only (§4 L2): a quote of before reads
     * none, and its bands are the snapshots it was sent with.
     */
    private QuoteFloorCheck.Result floorCheck(UUID pricingRequestId, Quote.Offer offer, boolean underLock) {
        List<com.stockflow.order.internal.domain.QuoteLine> measured = offer.lines().stream()
                .filter(QuoteFloorCheck::measured).toList();
        if (measured.isEmpty()) {
            return new QuoteFloorCheck.Result(List.of());
        }
        List<String> skus = measured.stream().map(line -> line.sku().code()).distinct().toList();
        // Every line, not only the measured: a KEEP line's cartons count in its SKU's charged break (SOAT-CODE-6 #3).
        return QuoteFloorCheck.of(offer.lines(), underLock
                ? marginPolicies.bandsOfRequestUnderLock(pricingRequestId, skus, today())
                : marginPolicies.bandsOfRequest(pricingRequestId, skus, today()));
    }

    /**
     * BR-Q15: refused while a break has no cost to price it from - 409 {@code QUOTE_PRICING_NOT_READY}, naming each
     * break and why (details.lines), so Sales can ask the Accountant for exactly those.
     */
    private static void requirePricingReady(Quote quote, QuoteFloorCheck.Result check,
                                            Map<String, PlateFeeRule.Verdict> plateVerdicts) {
        List<QuoteFloorCheck.NotReady> missing = check.notReady();
        // B2.5 (KE-HOACH 3.11.5): a SKU whose plates must be made again and nobody decided it yet, whose plates have no
        // price in the plate price list, or with no plate set at all, is not ready either - one refusal names every
        // line and why, the plates' reason beside the costs'.
        List<Map<String, Object>> plates = new ArrayList<>();
        for (QuoteLine line : quote.offer().lines()) {
            PlateFeeRule.Verdict verdict = plateVerdicts.get(line.sku().code());
            if (verdict != null && verdict.notReady()) {
                plates.add(Map.of("lineNo", line.lineNo(), "sku", line.sku().code(), "cartons", line.quantity(),
                        "reason", verdict.reason().name()));
            }
        }
        if (missing.isEmpty() && plates.isEmpty()) {
            return;
        }
        List<Map<String, Object>> lines = new ArrayList<>(missing.stream().map(m -> Map.<String, Object>of("lineNo",
                m.lineNo(), "sku", m.sku(), "cartons", m.cartons(), "reason", m.reason().name())).toList());
        lines.addAll(plates);
        throw new BusinessException(ErrorCode.QUOTE_PRICING_NOT_READY,
                "Quote %s: %d price break(s) or plate fee(s) have no cost to price them from yet".formatted(
                        quote.quoteNumber(), lines.size()), List.of(), Map.of("lines", lines),
                "refusal.quote.pricingNotReady", quote.quoteNumber(), lines.size());
    }

    /**
     * SOAT-CODE-6 #1: when the Sales Manager should have answered a review submitted {@code submitted} -
     * {@code price_review_due_hours} working hours later (KE-HOACH 3.8, the business calendar of
     * {@link com.stockflow.common.domain.BusinessHours}), as the pricing requests count theirs. Worked out once and stored
     * on the review ({@code due_at}); every reader takes it from there.
     */
    private Instant priceReviewDue(Instant submitted) {
        return com.stockflow.common.domain.BusinessHours.standard().plusWorkingHours(submitted,
                marginPolicies.company().priceReviewDueHours());
    }

    /**
     * What a review holds of the quote, measured at {@code at} (KE-HOACH 3.8): every measured break against its band,
     * then every plate fee against its plate charge (B2.5), at its floor - the set's cost - or below it, numbered by its
     * SKU's line. The one measurement a submission opens with, an approval decides on (D1) and the margins endpoint
     * shows.
     */
    private static List<QuotePriceReviews.Line> measuredLines(Quote.Offer offer, QuoteFloorCheck.Result check,
            Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> charges, Instant at) {
        List<QuotePriceReviews.Line> lines = new ArrayList<>(check.tiers().stream().map(t ->
                QuotePriceReviews.Line.goods(t.lineNo(), t.sku(), t.cartons(), t.unitPrice(), t.snapshot(at)))
                .toList());
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            com.stockflow.order.internal.domain.QuoteFee.PlateCharge charge = charges.get(fee.id());
            if (charge == null) {
                continue;
            }
            offer.lines().stream().filter(line -> line.sku().equals(fee.sku())).findFirst().ifPresent(line ->
                    lines.add(QuotePriceReviews.Line.plateFee(line.lineNo(), fee.sku().code(),
                            fee.amount().amount(), charge.cost(), charge.zone(fee.amount().amount()))));
        }
        return lines;
    }

    /**
     * What the quote's prices read against their bands, as Sales may see them (B2.3; BR-Q10): worked out now while it
     * is a draft not waiting for approval, read from the bands it was sent with afterwards - a cost or policy changed
     * since never moves it (KE-HOACH 3.7).
     */
    private PriceCheckView priceCheckView(Quote quote, Quote.Offer offer) {
        boolean frozen = quote.status() != QuoteStatus.DRAFT || quote.priceReviewPending();
        if (frozen) {
            List<com.stockflow.order.internal.domain.QuoteLine> banded = offer.lines().stream()
                    .filter(QuoteFloorCheck::measured).filter(com.stockflow.order.internal.domain.QuoteLine::banded)
                    .toList();
            // The plates as they were charged: a price saved since changes the list, not what was sent.
            List<com.stockflow.order.internal.domain.QuoteFee> sentFees = offer.fees().stream()
                    .filter(fee -> fee.plate() != null).toList();
            Map<UUID, List<PlateWork.Making>> sentMakings = plateWorks.charged(heldCharges(offer));
            Map<String, PlateWorks.Prints> prints = plateWorks.printsOf(sentFees.stream()
                    .map(fee -> fee.sku().code()).toList());
            List<PlateFeeCheck> sentPlates = sentFees.stream().map(fee -> {
                PlateWorks.Prints print = prints.getOrDefault(fee.sku().code(), PlateWorks.Prints.UNKNOWN);
                return new PlateFeeCheck(fee.sku().code(), PlateFeeRule.Decision.REQUIRED.name(), null,
                        fee.plate().floor(), null, fee.amount().amount(),
                        fee.plate().zone(fee.amount().amount()).name(), fee.belowPlateFloor(),
                        fee.plate().cause().name(), null, null, print.methodCode(), print.methodName(),
                        print.totalPlates(), sentMakings.getOrDefault(fee.id(), List.of()));
            }).toList();
            if (banded.isEmpty() && sentPlates.isEmpty()) {
                return null;
            }
            List<PriceCheckLine> lines = banded.stream().map(line -> {
                List<PriceCheckTier> tiers = line.tiers().stream().map(tier -> {
                    BandSnapshot band = tier.band();
                    String verdict = band.zone().forSales().name();
                    return new PriceCheckTier(tier.minQuantity(), tier.unitPrice().amount(), band.floorUnitPrice(),
                            band.suggestedUnitPrice(), null, verdict, band.zone().needsApproval());
                }).toList();
                return new PriceCheckLine(line.lineNo(), line.sku().code(), line.quantity(),
                        tiers.stream().anyMatch(PriceCheckTier::needsApproval), tiers);
            }).toList();
            return new PriceCheckView(lines.stream().anyMatch(PriceCheckLine::needsApproval)
                    || sentPlates.stream().anyMatch(PlateFeeCheck::needsApproval), true, true, lines, sentPlates);
        }
        QuoteFloorCheck.Result check = floorCheck(quote.pricingRequestId(), offer);
        Map<Integer, List<QuoteFloorCheck.TierCheck>> byLine = new java.util.LinkedHashMap<>();
        check.tiers().forEach(t -> byLine.computeIfAbsent(t.lineNo(), n -> new ArrayList<>()).add(t));
        Map<Integer, Integer> cartonsOf = new java.util.HashMap<>();
        offer.lines().forEach(line -> cartonsOf.put(line.lineNo(), line.quantity()));
        List<PriceCheckLine> lines = byLine.entrySet().stream().map(entry -> {
            List<PriceCheckTier> tiers = entry.getValue().stream().map(QuoteService::salesTier).toList();
            QuoteFloorCheck.TierCheck first = entry.getValue().get(0);
            return new PriceCheckLine(entry.getKey(), first.sku(), cartonsOf.getOrDefault(entry.getKey(), first.cartons()),
                    tiers.stream().anyMatch(PriceCheckTier::needsApproval), tiers);
        }).toList();
        List<PlateFeeCheck> plateChecks = plateChecks(quote, offer);
        return new PriceCheckView(check.needsApproval() || plateChecks.stream().anyMatch(PlateFeeCheck::needsApproval),
                check.notReady().isEmpty() && plateChecks.stream().noneMatch(p -> PlateFeeRule.Decision.NOT_READY
                        .name().equals(p.decision())), false, lines, plateChecks);
    }

    /**
     * B2.5 (KE-HOACH 3.11.5, 3.11.8): what the plate sets decide for each SKU of a draft, as Sales read it - required,
     * refused or waiting, why, the floor and the prefill, the fee on the draft against it, the set's status, the day it
     * is kept until, and the plates to make with their price ({@link PlateWork}).
     */
    private List<PlateFeeCheck> plateChecks(Quote quote, Quote.Offer offer) {
        Map<String, PlateFeeRule.Verdict> verdicts = plateVerdicts(quote, offer);
        // Decision of 19/12/2026: the day the plates are kept until is the customer portal's, from one method.
        Map<String, PlateWork> works = plateWorks.of(verdicts);
        List<PlateFeeCheck> checks = new ArrayList<>();
        for (PlateFeeRule.Verdict verdict : verdicts.values()) {
            // SOAT-CODE-8 #2: a fee left as prefilled reads as the floor of now, which the send gives it.
            BigDecimal amount = offer.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind
                            .PLATE_FEE && fee.sku().code().equals(verdict.sku()) && fee.amount() != null)
                    .map(fee -> fee.prefilled() && verdict.required() ? verdict.floor() : fee.amount().amount())
                    .findFirst().orElse(null);
            boolean below = verdict.required() && amount != null && amount.compareTo(verdict.floor()) < 0;
            String zone = !verdict.required() || amount == null ? null
                    : (below ? com.stockflow.order.internal.domain.PriceZone.BELOW_FLOOR
                    : com.stockflow.order.internal.domain.PriceZone.AT_OR_ABOVE_SUGGESTED).name();
            PlateFeeRule.SetFacts set = verdict.set();
            PlateWork work = works.get(verdict.sku());
            checks.add(new PlateFeeCheck(verdict.sku(), verdict.decision().name(), verdict.reason().name(),
                    verdict.floor(), verdict.prefill(), amount, zone, below,
                    set == null ? null : set.set().cause().name(), set == null ? null : set.set().status().name(),
                    work.keepUntil(), work.methodCode(), work.methodName(), work.totalPlates(), work.makings()));
        }
        return checks;
    }

    /** One measured break as Sales read it: no cost, no margin, BELOW_COST read as BELOW_FLOOR. */
    static PriceCheckTier salesTier(QuoteFloorCheck.TierCheck t) {
        return new PriceCheckTier(t.cartons(), t.unitPrice(), t.band() == null ? null : t.band().floorUnitPrice(),
                t.band() == null ? null : t.band().suggestedUnitPrice(), t.costValidUntil(),
                t.verdict().forSales().name(), t.needsApproval());
    }

    /** The review's breaks as Sales read them, grouped by line (B2.3): no cost, no margin, no BELOW_COST. */
    private static List<PriceCheckLine> reviewView(List<QuotePriceReviews.Line> reviewed) {
        Map<Integer, List<QuotePriceReviews.Line>> byLine = new java.util.TreeMap<>();
        reviewed.stream().filter(line -> line.kind() == QuotePriceReviews.Kind.GOODS)
                .forEach(line -> byLine.computeIfAbsent(line.lineNo(), n -> new ArrayList<>()).add(line));
        return byLine.entrySet().stream().map(entry -> {
            List<PriceCheckTier> tiers = entry.getValue().stream().map(line -> new PriceCheckTier(line.minCartons(),
                    line.price(), line.floorPrice(), line.suggestedPrice(), null, line.zone().forSales().name(),
                    line.zone().needsApproval())).toList();
            QuotePriceReviews.Line first = entry.getValue().get(0);
            return new PriceCheckLine(entry.getKey(), first.sku(), first.minCartons(),
                    tiers.stream().anyMatch(PriceCheckTier::needsApproval), tiers);
        }).toList();
    }

    /**
     * Builds and verifies the offer: every line is cartons of one of this customer's own SKUs, written in the SKU's
     * carton unit at its factor now (14 BR-08), its omitted tiers filled with the suggested price. An edit replaces
     * the lines (new ids); nothing was accepted on a draft.
     */
    private Quote.Offer offer(UUID customerId, UUID projectId, Draft draft) {
        return offer(customerId, projectId, draft, PlateFeeScope.NEW);
    }

    /**
     * What a draft's plate fees are drawn against (B2.5): {@code own} the SKUs whose plate fee is the quote's own (null:
     * every SKU; a supplement: the added ones, SOAT-CODE-8 #7), {@code previous} the plate fees of the draft before the
     * edit, by SKU (a fee left at its prefilled amount stays prefilled and follows the plates' cost, #2), and
     * {@code dropRefused} - a merge carrying the fees of the quote it joins drops one the rule now refuses instead of
     * refusing the merge (#4).
     */
    private record PlateFeeScope(java.util.Set<String> own,
                                 Map<String, com.stockflow.order.internal.domain.QuoteFee> previous,
                                 boolean dropRefused, java.util.Set<UUID> givenBack) {

        static final PlateFeeScope NEW = new PlateFeeScope(null, Map.of(), false, java.util.Set.of());

        static PlateFeeScope editing(Quote.Offer before, java.util.Set<String> own, boolean dropRefused) {
            return editing(before, own, dropRefused, java.util.Set.of());
        }

        /**
         * {@code givenBack}: the makings the supplement's order gives back (SOAT-CODE-14 M1) - owed, as the rule reads
         * them for the SKUs it adds.
         */
        static PlateFeeScope editing(Quote.Offer before, java.util.Set<String> own, boolean dropRefused,
                                     java.util.Set<UUID> givenBack) {
            Map<String, com.stockflow.order.internal.domain.QuoteFee> previous = new java.util.HashMap<>();
            before.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                    && fee.sku() != null).forEach(fee -> previous.put(fee.sku().code(), fee));
            return new PlateFeeScope(own, previous, dropRefused, givenBack);
        }

        /** Sales left the fee as it was prefilled: none typed, or the prefilled amount sent back unchanged. */
        boolean untouched(String sku, com.stockflow.common.domain.Money amount) {
            com.stockflow.order.internal.domain.QuoteFee before = previous.get(sku);
            return amount == null || before != null && before.prefilled()
                    && before.amount().amount().compareTo(amount.amount()) == 0;
        }
    }

    private Quote.Offer offer(UUID customerId, UUID projectId, Draft draft, PlateFeeScope plateScope) {
        return offer(customerId, projectId, draft, plateScope, null);
    }

    /**
     * {@code request} (quote rework 18/12): the pricing request the offer is drawn from - its lines name the request's
     * by SKU, an unpriced line starts from the request's own sheets, and the address is the request's snapshot. Null only
     * for an offer of before, read again (a supplement's KEEP lines are the order's).
     */
    private Quote.Offer offer(UUID customerId, UUID projectId, Draft draft, PlateFeeScope plateScope,
                              com.stockflow.order.internal.domain.PricingRequest request) {
        Objects.requireNonNull(draft, "draft");
        if (draft.lines() == null || draft.lines().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quote needs at least one line")
                    .localized("refusal.quote.noLine");
        }
        if (draft.validUntil() == null || !draft.validUntil().isAfter(clock.instant())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A quote is valid until a moment still ahead")
                    .localized("refusal.quote.validUntilPast");
        }
        List<String> skus = draft.lines().stream().map(line -> new Sku(line.sku()).code()).toList();
        requireOwnSkus(customerId, skus);
        requireInProject(projectId, skus);
        Map<String, UomConversion> cartonUnits = cartonUnits(skus);
        // 14 BR-21: each line's VAT follows its product's tax class, copied with the price; a product without one
        // leaves the line without a rate, and the quote is not sent until it has one. The rate is the one in force on
        // the quote's delivery day (QuoteTaxDay: the last batch the request asks for; owner 21/12/2026), not on the day
        // the offer is drawn up: the invoices take the rate of the day of delivery, so a quote of December 2026 for
        // March 2027 says the 10% its invoices will, not the 8% of NĐ 174/2025's reduction. One day for lines, carton
        // surcharges and fees alike. Batches either side of a rate change share the last one's rate; the earlier
        // batch's invoice takes its own day's and is flagged (TAX_RATE_DIFFERS_FROM_CONTRACT) for the accountant.
        Map<String, com.stockflow.product.api.TaxClass> classes = products.taxClassesOf(skus);
        Map<String, BigDecimal> rates = taxRates.onDay(
                com.stockflow.order.internal.domain.QuoteTaxDay.of(request, today()));
        // VC-1: once a line carries its surcharge, the shipping fee is theirs and never typed beside them.
        boolean surcharged = draft.lines().stream().anyMatch(line -> line.shippingSurchargePerCarton() != null);
        if (surcharged && draft.fees().stream().anyMatch(fee -> fee != null
                && fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE)) {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED, "The shipping fee is the sum of the "
                    + "lines' surcharges per carton; it is not typed beside them")
                    .localized("refusal.quote.shippingFeeTyped");
        }
        // VC-10: a draft saved now always has its batches - one when Sales gave none - and each line its split.
        int batches = draft.plannedDeliveryBatches() == null ? 1 : draft.plannedDeliveryBatches();
        boolean batchesValid = batches >= 1 && batches <= com.stockflow.order.internal.domain.DeliveryBatchSplit.MAX_BATCHES;
        Map<Integer, PriceTier> byCarton = cartonPriced(draft.lines(), cartonUnits);
        // B2.3 (KE-HOACH 3.5): a line Sales left without a price starts from its suggested price, read once for every
        // such line from the costs and policy in force today; no cost, and it stays for Sales to price.
        List<String> unpriced = new ArrayList<>();
        for (int i = 0; i < draft.lines().size(); i++) {
            Line line = draft.lines().get(i);
            if (!byCarton.containsKey(i) && (line.tiers() == null || line.tiers().isEmpty())) {
                unpriced.add(new Sku(line.sku()).code());
            }
        }
        com.stockflow.order.internal.domain.CostBands suggestions = unpriced.isEmpty() ? null
                : marginPolicies.bandsOfRequest(request == null ? null : request.id(),
                        unpriced.stream().distinct().toList(), today());
        Map<String, UUID> requestLines = new java.util.HashMap<>();
        if (request != null) {
            request.lines().forEach(asked -> requestLines.put(asked.sku(), asked.id()));
        }
        List<QuoteLine> lines = new ArrayList<>();
        int lineNo = 1;
        int index = 0;
        for (Line line : draft.lines()) {
            Sku sku = new Sku(line.sku());
            UomConversion carton = cartonUnits.get(sku.code());
            PriceTier perCarton = byCarton.get(index++);
            List<PriceTier> tiers = perCarton != null ? List.of(perCarton)
                    : line.tiers() != null && !line.tiers().isEmpty()
                    ? line.tiers().stream().map(t -> PriceTier.of(t.minQuantity(), t.unitPrice())).toList()
                    : suggestedTiers(suggestions, sku, line.cartons());
            String taxClass = classes.containsKey(sku.code()) ? classes.get(sku.code()).name() : null;
            List<Integer> split = line.batchCartons() != null ? line.batchCartons() : !batchesValid ? null
                    : com.stockflow.order.internal.domain.DeliveryBatchSplit.even(line.cartons(), batches);
            lines.add(QuoteLine.carton(Identifiers.newId(), lineNo++, sku, carton.id(), carton.factor(), line.cartons(),
                    tiers, null, null, taxClass, taxClass == null ? null : rates.get(taxClass), split,
                    line.shippingSurchargePerCarton()).withCartonSurcharge(cartonSurcharge(index - 1, line))
                    .fromPricingRequestLine(requestLines.get(sku.code())));
        }
        BigDecimal derived = surcharged ? com.stockflow.order.internal.domain.FreightBudgetMath.fee(lines.stream()
                .map(l -> new com.stockflow.order.internal.domain.FreightBudgetMath.Surcharge(l.quantity(),
                        l.shippingSurchargePerCarton())).toList()) : null;
        List<com.stockflow.order.internal.domain.QuoteFee> fees = fees(draft.fees(), lines, classes, rates, derived,
                plateScope);
        // VC-7: the address, snapshotted now from the customer's book; the province is the address's.
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address = request == null ? null
                : quoteAddress(request.address());
        String provinceCode = draft.deliveryProvinceCode();
        String provinceName = draft.deliveryProvinceName();
        if (address != null) {
            if (provinceCode != null && !provinceCode.isBlank() && !provinceCode.strip().equals(address.provinceCode())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The delivery province is the delivery "
                        + "address's, " + address.provinceCode(), List.of(FieldError.localized("deliveryProvinceCode",
                        "the province of the delivery address", null, "refusal.quote.deliveryProvinceOfAddress",
                        address.provinceCode()))).localized("refusal.quote.deliveryProvinceOfAddress",
                        address.provinceCode());
            }
            provinceCode = address.provinceCode();
            provinceName = address.provinceName();
        }
        // The requested date is the request's, frozen when Sales confirmed it; only a typed one must lie ahead.
        if (request == null && draft.requestedDeliveryDate() != null && draft.requestedDeliveryDate().isBefore(today())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "The requested delivery date cannot be in the past").localized("refusal.quote.requestedDatePast");
        }
        return new Quote.Offer(draft.validUntil().truncatedTo(java.time.temporal.ChronoUnit.MICROS), draft.terms(),
                draft.requestedDeliveryDate(), lines, fees, batches, provinceCode, provinceName, address, null);
    }

    /** The request's address snapshot as the quote keeps it (the customer accepts it with the offer, VC-8). */
    static com.stockflow.order.internal.domain.QuoteDeliveryAddress quoteAddress(
            com.stockflow.order.internal.domain.PricingDeliveryAddress a) {
        return a == null ? null : new com.stockflow.order.internal.domain.QuoteDeliveryAddress(a.addressId(),
                a.recipientName(), a.phone(), a.line1(), a.line2(), a.wardCode(), a.wardName(), a.provinceCode(),
                a.provinceName(), a.countryCode(), a.postalCode(), a.geo());
    }

    /**
     * What a quote must be to go to the customer (quote rework 18/12, §1.5; HOP-DONG-API 6.4), after the offer's own
     * checks: drawn from a pricing request, delivered to its address, and that request still the one in force - a
     * revision supersedes it, and the quote is rebased first ({@code QUOTE_PRICING_REQUEST_SUPERSEDED}). No origin
     * warehouse, shipping surcharge or estimate any more: the unit cost carries the freight. Read-only.
     */
    private void requireRequestReady(Quote quote, Instant now) {
        quote.requireOfferReady(now);
        quote.requireDeliveryPlan();
        com.stockflow.order.internal.domain.PricingRequest request = pricingRequests
                .findById(quote.pricingRequestId()).orElseThrow();
        if (request.status() == com.stockflow.order.internal.domain.PricingRequestStatus.SUPERSEDED
                || request.status() == com.stockflow.order.internal.domain.PricingRequestStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.QUOTE_PRICING_REQUEST_SUPERSEDED, "Pricing request "
                    + request.requestNumber() + " of quote " + quote.quoteNumber() + " is " + request.status()
                    + ": rebase the quote on its newer revision first", List.of(),
                    Map.<String, Object>of("status", request.status().name()));
        }
    }

    /**
     * A SKU still produced for the first time when the quote is sent has its plate fee (14 BR-17): the draft got one when
     * it was last edited, but an order of the SKU may have been cancelled since, or the draft may predate fee lines.
     * Sales edits the draft, which adds it, and prices or waives it. The other way round, the plate is charged once
     * (QD4): a SKU produced since the draft was edited - confirmed on an order, or in production - is refused with its
     * plate fee still on; Sales edits the draft and takes the fee off (an edit that keeps it is refused as well).
     */
    private Map<String, PlateFeeRule.Verdict> requirePlateFees(Quote quote) {
        return requirePlateFees(quote, false);
    }

    /**
     * {@link #requirePlateFees(Quote)}; at an approval ({@code approving}) the refusals tell the Sales Manager to return
     * the quote to Sales - only Sales edit it (SOAT-CODE-12 F4).
     */
    private Map<String, PlateFeeRule.Verdict> requirePlateFees(Quote quote, boolean approving) {
        Map<String, PlateFeeRule.Verdict> verdicts = plateVerdicts(quote);
        java.util.Set<String> withFee = quote.offer().fees().stream()
                .filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE)
                .map(fee -> fee.sku().code()).filter(verdicts::containsKey)
                .collect(java.util.stream.Collectors.toSet());
        List<String> missing = verdicts.values().stream().filter(PlateFeeRule.Verdict::required)
                .map(PlateFeeRule.Verdict::sku).filter(sku -> !withFee.contains(sku)).sorted().toList();
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_MISSING, ("Quote %s: %s needs plates made and has "
                    + "no plate fee; edit the quote to add it").formatted(quote.quoteNumber(), missing), List.of(),
                    Map.of("skus", missing), approving ? "refusal.quote.plateFeeMissingReturn"
                            : "refusal.quote.plateFeeMissing", quote.quoteNumber(), String.join(", ", missing));
        }
        List<String> charged = verdicts.values().stream().filter(PlateFeeRule.Verdict::refused)
                .map(PlateFeeRule.Verdict::sku).filter(withFee::contains).sorted().toList();
        if (!charged.isEmpty()) {
            Map<String, String> reasons = new java.util.TreeMap<>();
            charged.forEach(sku -> reasons.put(sku, verdicts.get(sku).reason().name()));
            throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, ("Quote %s: %s carries a plate fee it must "
                    + "not (%s); edit the quote to take it off").formatted(quote.quoteNumber(), charged, reasons),
                    List.of(), Map.of("skus", charged, "reasons", reasons), approving
                            ? "refusal.quote.plateFeeNoMakingLeft" : "refusal.quote.plateFeeProduced",
                    quote.quoteNumber(), String.join(", ", charged));
        }
        return verdicts;
    }

    /**
     * B2.5 (KE-HOACH 3.11.5): what the plate sets decide for each SKU of {@code offer} whose plate fee is the quote's
     * own - every SKU of a quote, an added one of a supplement (§6.1: a supplement carries the order's plate fees for
     * the lines it keeps or changes). Empty for a legacy quote, which has no fee lines.
     */
    private Map<String, PlateFeeRule.Verdict> plateVerdicts(Quote quote) {
        return plateVerdicts(quote, quote.offer());
    }

    /**
     * {@link #plateVerdicts(Quote)} of {@code offer}, an offer of {@code quote}. A supplement's added SKUs read the
     * makings its order gives back as owed (SOAT-CODE-14 M1): their own plate fee pays for them.
     */
    private Map<String, PlateFeeRule.Verdict> plateVerdicts(Quote quote, Quote.Offer offer) {
        if (offer.legacy()) {
            return Map.of();
        }
        List<String> skus = offer.lines().stream().filter(line -> line.amendment() == null
                        || line.amendment().role() == QuoteLine.LineRole.ADD)
                .map(line -> line.sku().code()).distinct().toList();
        if (skus.isEmpty()) {
            return Map.of();
        }
        java.util.Set<UUID> givenBack = java.util.Set.of();
        if (quote.supplement() != null) {
            java.util.Set<String> kept = new java.util.HashSet<>();
            offer.lines().stream().filter(line -> line.amendment() != null
                    && line.amendment().role() != QuoteLine.LineRole.ADD).forEach(line -> kept.add(line.sku().code()));
            givenBack = plates.givenBackOn(quote.supplement().amendsOrderId(), kept);
        }
        return PlateFeeRule.decide(skus, factsGivingBack(skus, givenBack), plateFeeSkus(offer));
    }

    /**
     * The plate facts of {@code skus}, each set of {@code givenBack} - a making a supplement's order gives back when it
     * is applied (SOAT-CODE-14 M1) - read as it will be then: owed, no order carrying it.
     */
    private Map<String, List<PlateFeeRule.SetFacts>> factsGivingBack(java.util.Collection<String> skus,
                                                                    java.util.Set<UUID> givenBack) {
        Map<String, List<PlateFeeRule.SetFacts>> facts = plates.feeFacts(skus);
        if (givenBack.isEmpty()) {
            return facts;
        }
        Map<String, List<PlateFeeRule.SetFacts>> read = new LinkedHashMap<>();
        facts.forEach((sku, sets) -> read.put(sku, sets.stream().map(f -> givingBack(f, givenBack)).toList()));
        return read;
    }

    private static PlateFeeRule.SetFacts givingBack(PlateFeeRule.SetFacts facts, java.util.Set<UUID> givenBack) {
        if (facts == null) {
            return null;
        }
        com.stockflow.order.internal.domain.PlateSet set = facts.set();
        if (givenBack.contains(set.id()) && set.feeState() == com.stockflow.order.internal.domain.PlateFeeState.CARRIED
                && set.status() == com.stockflow.order.internal.domain.PlateSetStatus.NOT_MADE) {
            set = set.feeReleased();
        }
        return new PlateFeeRule.SetFacts(set, facts.expired(), facts.keepUntil(), facts.remade(),
                givingBack(facts.base(), givenBack));
    }

    /** The plate charge each fee of {@code offer} holds since it was sent, or sent for review, by fee id. */
    private static Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> heldCharges(Quote.Offer offer) {
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> held = new LinkedHashMap<>();
        offer.fees().stream().filter(fee -> fee.plate() != null).forEach(fee -> held.put(fee.id(), fee.plate()));
        return held;
    }

    /** The SKUs whose plate fee line is on {@code offer}: a making shared on the quote stays on them (SOAT-CODE-8 #4). */
    private static java.util.Set<String> plateFeeSkus(Quote.Offer offer) {
        return offer.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).map(fee -> fee.sku().code()).collect(java.util.stream.Collectors.toSet());
    }

    /** The floor of each required plate fee, by SKU (SOAT-CODE-8 #2: what a prefilled fee follows). */
    private static Map<String, BigDecimal> plateFloors(Map<String, PlateFeeRule.Verdict> verdicts) {
        Map<String, BigDecimal> floors = new java.util.HashMap<>();
        verdicts.values().stream().filter(PlateFeeRule.Verdict::required)
                .forEach(verdict -> floors.put(verdict.sku(), verdict.floor()));
        return floors;
    }

    /**
     * B2.5: the plate charge of each plate fee {@code verdicts} require, by fee id - what the send takes (c.13), every
     * making of it ({@code quote_fee_line_making}).
     */
    private static Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> plateCharges(Quote.Offer offer,
            Map<String, PlateFeeRule.Verdict> verdicts) {
        Map<UUID, com.stockflow.order.internal.domain.QuoteFee.PlateCharge> charges = new java.util.HashMap<>();
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            if (fee.kind() != com.stockflow.order.api.FeeKind.PLATE_FEE || fee.amount() == null) {
                continue;
            }
            PlateFeeRule.Verdict verdict = verdicts.get(fee.sku().code());
            if (verdict != null && verdict.required()) {
                // SOAT-CODE-9 #1: every making the SKU's fee pays for - its own plates, the bases it prints with.
                charges.put(fee.id(), com.stockflow.order.internal.domain.QuoteFee.PlateCharge.of(verdict.makings()
                        .stream().map(m -> new com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making(
                                m.setId(), m.set().set().cause(), m.cost())).toList()));
            }
        }
        return charges;
    }

    /**
     * B2.5 (KE-HOACH 3.11.5 "Đơn mang phí"): order {@code orderId}, just converted from {@code quote}, carries the fee
     * of every making the quote's plate fees charge - the set each was sent with (c.13), or, for a quote sent before the
     * rule, the making the plate sets name now when they still require the fee (otherwise nothing is recorded: what
     * was agreed then is not refused now). A set made for every run records nothing. Lock order: the quote, the order
     * (created by this transaction), then {@code plate-set:<sku>} and the sets ({@link PlateSetService#recordFees}).
     */
    private void recordPlateFees(Quote quote, UUID orderId, UUID by) {
        Map<UUID, String> charged = new java.util.TreeMap<>();
        List<String> unsnapshotted = new ArrayList<>();
        for (com.stockflow.order.internal.domain.QuoteFee fee : quote.offer().fees()) {
            if (fee.kind() != com.stockflow.order.api.FeeKind.PLATE_FEE) {
                continue;
            }
            if (fee.plate() != null) {
                // SOAT-CODE-9 #1: each making it was sent with; a PER_RUN set is skipped by recordFees.
                fee.plate().makings().forEach(m -> charged.put(m.setId(), fee.sku().code()));
            } else {
                unsnapshotted.add(fee.sku().code());
            }
        }
        if (!unsnapshotted.isEmpty()) {
            for (PlateFeeRule.Verdict verdict : PlateFeeRule.decide(unsnapshotted, plates.feeFacts(unsnapshotted))
                    .values()) {
                verdict.recordedSets().forEach(setId -> charged.putIfAbsent(setId, verdict.sku()));
                if (verdict.refused()) {
                    // SOAT-CODE-8 #6: a fee agreed before the rule is not refused now, so it may pay for a making
                    // another order carries or the company bears - known, kept, and said here for the accountant.
                    log.warn("Quote {} (sent before the plate fee rule) converts with a plate fee of {} the rule "
                            + "refuses now ({})", quote.quoteNumber(), verdict.sku(), verdict.reason());
                }
            }
        }
        // C5, SOAT-CODE-12 F6: also with nothing charged - a making the order prints with and nobody pays is told.
        plates.recordFees(orderId, charged, plateFeeOwners(quote.offer()), by);
    }

    /** The SKUs of {@code offer} whose plate fee is the quote's own: every SKU, an added one of a supplement (§6.1). */
    private static List<String> plateFeeOwners(Quote.Offer offer) {
        return offer.lines().stream().filter(line -> line.amendment() == null
                        || line.amendment().role() == QuoteLine.LineRole.ADD)
                .map(line -> line.sku().code()).distinct().sorted().toList();
    }

    /**
     * The fee lines of a draft (14 BR-20; B2.5, BR-Q24): a plate fee for each SKU on it whose plate sets require one
     * ({@link PlateFeeRule}) - added by the system, its amount the one Sales typed, else the plates' cost (KE-HOACH
     * 3.11.5: prefilled with the floor) - and the shipping fee, at most one: the sum of the lines' surcharges
     * ({@code derivedShipping}, VC-1) once a line carries one, else the one Sales typed (a draft of the old form, O-13).
     * A plate fee the plate sets refuse (a usable set, a making carried or borne by the company), or for a SKU not on
     * the quote, is refused rather than dropped. A SKU waiting for the plates' remake cost keeps the fee Sales typed, if
     * any, unprefilled: the quote is not sent before the cost is entered.
     */
    private List<com.stockflow.order.internal.domain.QuoteFee> fees(List<Fee> given, List<QuoteLine> lines,
                                                                     Map<String, com.stockflow.product.api.TaxClass> classes,
                                                                     Map<String, BigDecimal> rates,
                                                                     BigDecimal derivedShipping, PlateFeeScope scope) {
        List<String> skus = lines.stream().map(line -> line.sku().code()).distinct().toList();
        // SOAT-CODE-8 #7: the rule decides over the SKUs whose plate fee is the quote's own, as the send does.
        List<String> feeSkus = scope.own() == null ? skus : skus.stream().filter(scope.own()::contains).toList();
        // SOAT-CODE-8 #4: a making two SKUs print with stays on the SKU whose fee line the draft carries.
        java.util.Set<String> preferred = new java.util.HashSet<>(scope.previous().keySet());
        given.stream().filter(fee -> fee != null && fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).forEach(fee -> preferred.add(new Sku(fee.sku()).code()));
        Map<String, PlateFeeRule.Verdict> verdicts = feeSkus.isEmpty() || lines.getFirst().legacy() ? Map.of()
                : PlateFeeRule.decide(feeSkus, factsGivingBack(feeSkus, scope.givenBack()), preferred);
        Map<String, com.stockflow.common.domain.Money> plates = new LinkedHashMap<>();
        Map<String, BigDecimal> plateRates = new java.util.HashMap<>();
        com.stockflow.common.domain.Money shipping = null;
        List<FieldError> errors = new ArrayList<>();
        for (int i = 0; i < given.size(); i++) {
            Fee fee = given.get(i);
            String field = "fees[" + i + "]";
            if (fee == null || fee.kind() == null) {
                errors.add(FieldError.localized(field + ".kind", "PLATE_FEE or SHIPPING_FEE", "NotNull",
                        "refusal.quote.feeKind"));
                continue;
            }
            if (fee.kind() == com.stockflow.order.api.FeeKind.CARTON_SURCHARGE) {
                // Pricing plan section 4: the lines' surcharges make it; it is never typed beside them.
                errors.add(FieldError.localized(field + ".kind", "a carton surcharge is set on its line, with its "
                        + "reason", "CARTON_SURCHARGE", "refusal.quote.cartonSurchargeTyped"));
                continue;
            }
            if (fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE) {
                if (shipping != null || fee.amount() == null) {
                    errors.add(FieldError.localized(field, "one shipping fee at most, with its amount",
                            "SHIPPING_FEE", "refusal.quote.shippingFeeOneWithAmount"));
                    continue;
                }
                shipping = feeAmount(field, fee.amount(), errors);
                continue;
            }
            String sku = fee.sku() == null ? null : new Sku(fee.sku()).code();
            if (sku == null || !skus.contains(sku)) {
                errors.add(FieldError.localized(field + ".sku", "a plate fee is for a SKU on the quote", "PLATE_FEE",
                        "refusal.quote.plateFeeSku"));
            } else if (verdicts.containsKey(sku) && verdicts.get(sku).refused() && scope.dropRefused()) {
                continue;   // SOAT-CODE-8 #4: a merge drops a fee the rule refuses, as Sales would without approval
            } else if (verdicts.containsKey(sku) && verdicts.get(sku).refused()) {
                errors.add(FieldError.localized(field + ".sku", "%s has no plate fee to charge (%s, BR-Q24)"
                        .formatted(sku, verdicts.get(sku).reason()), "PLATE_FEE", "refusal.quote.plateFeeReorder",
                        sku));
            } else if (plates.containsKey(sku)) {
                errors.add(FieldError.localized(field + ".sku", "one plate fee per SKU", "PLATE_FEE",
                        "refusal.quote.onePlateFee", sku));
            } else {
                plates.put(sku, fee.amount() == null ? null : feeAmount(field, fee.amount(), errors));
                if (fee.taxRate() != null) {
                    plateRates.put(sku, plateRate(field, fee.taxRate(), errors));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid fee lines", errors, Map.of(),
                    "refusal.quote.feeLinesInvalid");
        }
        if (derivedShipping != null) {
            // VC-1: the lines' surcharges make the fee line - there above 0, absent at 0 (14 BR-20).
            shipping = derivedShipping.signum() > 0
                    ? new com.stockflow.common.domain.Money(derivedShipping, com.stockflow.common.domain.Money.VND)
                    : null;
        }
        List<com.stockflow.order.internal.domain.QuoteFee> fees = new ArrayList<>();
        for (String sku : skus) {
            PlateFeeRule.Verdict verdict = verdicts.get(sku);
            if (verdict == null || verdict.refused() || verdict.notReady() && !plates.containsKey(sku)) {
                continue;
            }
            String taxClass = classes.containsKey(sku) ? classes.get(sku).name() : null;
            com.stockflow.common.domain.Money amount = plates.get(sku);
            BigDecimal rate = plateRates.get(sku);
            // KE-HOACH 3.11.5: what Sales left empty starts from the plates' cost, the fee's floor (accepted: Sales see
            // what the plates cost, R5); Sales may raise it, or lower it and wait for the Sales Manager. SOAT-CODE-8 #2:
            // left as prefilled - none typed, or the prefilled amount sent back - it follows the cost of now.
            boolean prefilled = verdict.prefill() != null && scope.untouched(sku, amount);
            if (prefilled) {
                amount = new com.stockflow.common.domain.Money(verdict.prefill(), com.stockflow.common.domain.Money.VND);
            }
            // Pricing round 2 item 3: Sales typed -> the STANDARD rate of the quote's tax day (the default plate
            // fees and their own rates are gone with B2.5). Never the SKU's goods class: a plate is a service, not the cups.
            if (rate == null || taxClass == null) {
                taxClass = com.stockflow.order.internal.domain.TaxRates.STANDARD;
            }
            fees.add(new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(),
                    com.stockflow.order.api.FeeKind.PLATE_FEE, new Sku(sku), amount, taxClass,
                    rate != null ? rate : rates.get(com.stockflow.order.internal.domain.TaxRates.STANDARD), null,
                    prefilled));
        }
        // Pricing plan section 4: each surcharged line's CARTON_SURCHARGE, at the line's class and rate.
        fees.addAll(Quote.Offer.derivedCartonSurcharges(lines));
        if (shipping != null) {
            String standard = com.stockflow.order.internal.domain.TaxRates.STANDARD;
            fees.add(new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(),
                    com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, shipping, standard, rates.get(standard)));
        }
        return fees;
    }

    /** A fee as entered: whole VND, checked before {@code Money} would round 100.5 to 101 without a word. */
    private static com.stockflow.common.domain.Money feeAmount(String field, BigDecimal amount, List<FieldError> errors) {
        if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 0) {
            errors.add(FieldError.localized(field + ".amount", "a whole VND amount, 0 or more", "Digits",
                    "refusal.quote.feeAmount"));
            return null;
        }
        return new com.stockflow.common.domain.Money(amount, com.stockflow.common.domain.Money.VND);
    }

    /**
     * kltn-docs 14 BR-04, 13 BR-02, at every step: each SKU is one of this customer's own. Another customer's answers
     * {@code VARIANT_NOT_FOUND}, as if it did not exist; a stock variant, a blank or an unknown code is refused naming
     * the lines, on {@code lines[i].sku}.
     */
    private void requireOwnSkus(UUID customerId, List<String> skus) {
        customerSkus.requireVisibleTo(skus, customerId);
        Map<String, UUID> owners = customerSkus.ownersOf(skus);
        List<FieldError> errors = new ArrayList<>();
        List<String> foreign = new ArrayList<>();
        for (int i = 0; i < skus.size(); i++) {
            if (!customerId.equals(owners.get(skus.get(i)))) {
                errors.add(FieldError.localized("lines[" + i + "].sku", "%s is not a SKU of this customer"
                        .formatted(skus.get(i)), "CUSTOMER_SKU_REQUIRED", "refusal.quote.notCustomerSku", skus.get(i)));
                foreign.add(skus.get(i));
            }
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.CUSTOMER_SKU_REQUIRED, "A quote line is one of the customer's own "
                    + "SKUs: " + String.join(", ", errors.stream().map(FieldError::message).toList()), errors,
                    Map.of(), "refusal.quote.customerSkuRequired", String.join(", ", foreign));
        }
    }

    /**
     * Flow audit 2026-12-03 §2.2: the project is one of the customer's; another customer's, or none, answers 404 as if
     * it did not exist (read through {@code design :: api}).
     */
    private void requireProjectOf(UUID customerId, UUID projectId) {
        customerDesigns.project(projectId).filter(project -> customerId.equals(project.customerId()))
                .orElseThrow(() -> new NotFoundException("design-project", projectId));
    }

    /**
     * Flow audit 2026-12-03 §2.2: every SKU is of a design in the quote's project now; {@code tg_quote_line_in_project}
     * says it again. Not asked of a legacy quote, which has no project (decision 9.5: it goes on as it was).
     */
    private void requireInProject(UUID projectId, List<String> skus) {
        if (projectId == null) {
            return;
        }
        Map<String, com.stockflow.design.api.SkuDesign> designs = skuDesigns.ofSkus(skus.stream().distinct().toList());
        List<String> outside = skus.stream().distinct().filter(sku -> designs.get(sku) == null
                || !projectId.equals(designs.get(sku).projectId())).toList();
        if (!outside.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_LINE_OUTSIDE_PROJECT, "These SKUs are not of designs in the "
                    + "quote's project: " + String.join(", ", outside), List.of(),
                    Map.of("skus", outside, "projectId", projectId), "refusal.quote.lineOutsideProject",
                    String.join(", ", outside));
        }
    }

    /**
     * A quote that is sent, accepted or converted holds cartons of the customer's own SKUs: not a legacy quote on blanks
     * and designs (QD-16), and every SKU still the customer's (14 BR-04).
     */
    private void requireCustomerSkus(Quote quote, String verb) {
        if (quote.offer().legacy()) {
            throw new BusinessException(ErrorCode.QUOTE_LINES_LEGACY, ("Quote %s was drafted on blanks and designs, "
                    + "before the customer's own SKUs: it is not %s. Revise a draft onto the customer's SKUs, or draft "
                    + "a new quote").formatted(quote.quoteNumber(), verb))
                    .localized("refusal.quote.legacy", quote.quoteNumber());
        }
        requireOwnSkus(quote.customerId(), quote.offer().lines().stream().map(line -> line.sku().code()).toList());
    }

    /**
     * The carton unit of each SKU (kltn-docs 01 BR-03, BR-11): its one active packing unit of more than one piece
     * ({@link UomConversion#cartonOf}). None is refused: the SKU is sold by the carton and nothing is guessed.
     */
    /**
     * F3 (owner decision 2026-12-03, option B): the lines priced by the carton, each as its one tier - from the line's
     * cartons, at the price of one piece the carton's price divides into - by the line's index. Every line is checked
     * before anything is refused, so one answer names every line at fault: a carton price beside tiers is
     * {@code VALIDATION_FAILED}; one that does not divide by the carton's pieces is
     * {@code QUOTE_CARTON_PRICE_NOT_DIVISIBLE}, with the two nearest prices that do in {@code details.lines} (the lower
     * null when no whole price of one piece is below it). The price check (D40) then reads the tier as any other.
     */
    static Map<Integer, PriceTier> cartonPriced(List<Line> lines, Map<String, UomConversion> cartonUnits) {
        Map<Integer, PriceTier> tiers = new java.util.HashMap<>();
        List<FieldError> mixed = new ArrayList<>();
        List<FieldError> undivided = new ArrayList<>();
        List<Map<String, Object>> suggestions = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            if (line.cartonPrice() == null) {
                continue;
            }
            String field = "lines[%d].cartonPrice".formatted(i);
            if (line.tiers() != null && !line.tiers().isEmpty()) {
                mixed.add(FieldError.localized(field, "send either cartonPrice or tiers", "CartonPriceWithTiers",
                        "refusal.quote.cartonPriceWithTiers"));
                continue;
            }
            int perCarton = cartonUnits.get(new Sku(line.sku()).code()).factor();
            BigDecimal price = line.cartonPrice();
            BigDecimal[] split = price.divideAndRemainder(BigDecimal.valueOf(perCarton));
            if (split[1].signum() != 0) {
                BigDecimal lower = split[0].multiply(BigDecimal.valueOf(perCarton));
                BigDecimal higher = lower.add(BigDecimal.valueOf(perCarton));
                undivided.add(FieldError.localized(field, "does not divide by the carton's %d pieces".formatted(
                        perCarton), "CartonPriceNotDivisible", "refusal.quote.cartonPriceNotDivisible", perCarton,
                        lower.signum() > 0 ? lower.toPlainString() : "-", higher.toPlainString()));
                Map<String, Object> suggestion = new java.util.LinkedHashMap<>();
                suggestion.put("index", i);
                suggestion.put("sku", line.sku());
                suggestion.put("unitsPerCarton", perCarton);
                suggestion.put("cartonPrice", price);
                suggestion.put("lower", lower.signum() > 0 ? lower : null);
                suggestion.put("higher", higher);
                suggestions.add(suggestion);
                continue;
            }
            tiers.put(i, PriceTier.of(line.cartons(), split[0]));
        }
        if (!mixed.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A line is priced by the carton or by tiers, not "
                    + "both", mixed).localized("refusal.quote.cartonPriceWithTiers");
        }
        if (!undivided.isEmpty()) {
            Map<String, Object> details = new java.util.HashMap<>();
            details.put("lines", suggestions);
            throw new BusinessException(ErrorCode.QUOTE_CARTON_PRICE_NOT_DIVISIBLE, "The price of a carton divides by "
                    + "its pieces: the price of one piece is whole VND", undivided, details)
                    .localized("refusal.quote.cartonPriceNotDivisibleAny");
        }
        return tiers;
    }

    private Map<String, UomConversion> cartonUnits(List<String> skus) {
        Map<String, List<UomConversion>> declared = units.conversionsOf(skus.stream().distinct().map(Sku::new).toList());
        Map<String, UomConversion> cartons = new java.util.HashMap<>();
        List<String> missing = new ArrayList<>();
        for (String sku : skus.stream().distinct().toList()) {
            UomConversion.cartonOf(declared.getOrDefault(sku, List.of()))
                    .ifPresentOrElse(carton -> cartons.put(sku, carton), () -> missing.add(sku));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_MISSING, ("%s has no single carton unit (01 BR-03): set "
                    + "its carton specification").formatted(String.join(", ", missing)))
                    .localized("refusal.quote.cartonSpecMissing", String.join(", ", missing));
        }
        return cartons;
    }

    /**
     * The tier a line Sales left unpriced starts from (B2.3; KE-HOACH 3.5): the suggested price of one unit, from the
     * line's cartons - read at that many cartons, so at the cost break they fall in. None when there is no cost to price
     * it from (no sheet, lapsed, below its lowest break): Sales price it, or wait for the Accountant.
     */
    private static List<PriceTier> suggestedTiers(com.stockflow.order.internal.domain.CostBands bands, Sku sku,
                                                  int cartons) {
        com.stockflow.order.internal.domain.CostBands.Reading reading = bands.read(sku.code(), cartons);
        return reading.priced() ? List.of(PriceTier.of(cartons, reading.band().suggestedUnitPrice())) : List.of();
    }

    /**
     * Tells Sales that the customer's step made the next one theirs. Published in this transaction and
     * delivered after commit to the Sales account that sent the quote, which the notification module resolves when
     * it delivers (gone, inactive or without e-mail: the active Sales team takes over, N1). Ids only in the stored
     * event: no customer name, no e-mail address.
     */
    private void notifySales(Quote quote, CustomerActedOnQuote.Action action, UUID salesUserId, Instant at) {
        events.publishEvent(new CustomerActedOnQuote(quote.id(), quote.quoteNumber(), quote.customerId(), action,
                salesUserId, at));
    }

    /**
     * Records a move of the quote in its history and tells the modules that follow quotes - the chat's quote card above
     * all (kltn-docs 16 §4.3 step 7: the card shows the quote as it is, wherever the customer acted). One place for both,
     * so no move is recorded without being told. Published in this transaction, delivered after commit.
     */
    private void transition(Quote quote, int revision, QuoteStatus from, QuoteStatus to, String reason, String offer,
                            Instant at, UUID by) {
        quotes.recordTransition(quote.id(), revision, from, to, reason, offer, at, by);
        events.publishEvent(new com.stockflow.contracts.QuoteStatusChanged(quote.id(), quote.quoteNumber(),
                quote.customerId(), revision, from == null ? null : from.name(), to.name(), by, at));
    }

    // ---- Merge asks (flow audit 2026-12-03 §4): the quote's side, called by ProjectDealsAdapter and QuoteMergeService
    // in their transactions, after the locks they take first (L1: the customer's request; L2: project, request).

    /** The quote locked FOR UPDATE and read as it is now; 404 for none. */
    Quote lockForMerge(UUID quoteId) {
        return quotes.findByIdForUpdate(Objects.requireNonNull(quoteId, "quoteId"))
                .orElseThrow(() -> new NotFoundException("quote", quoteId));
    }

    /** §6.3: the open supplementary quote of the order {@code base} became, locked; empty when none is open. */
    Optional<Quote> openSupplementOf(Quote base) {
        return base.convertedOrderId() == null ? Optional.empty()
                : quotes.liveSupplementOf(base.convertedOrderId()).map(this::lockForMerge);
    }

    /** The quote's version as stored: what the customer and Sales name (a merge ask, an absorption). */
    long versionOf(Quote quote) {
        return search.findRow(quote.id()).orElseThrow().version();
    }

    /** The quote as Sales read it. */
    QuoteView backOfficeView(Quote quote) {
        return view(quote);
    }

    /**
     * §4.3: the customer asked to merge into a quote they were sent; the system asks its changes for them, on the same
     * path as their own "ask for changes" - history, the chat's card, Sales told - with what they asked in words.
     */
    void requestChangesForMerge(Quote quote, UUID customerUserId, String feedback) {
        QuoteStatus from = quote.status();
        quote.requestChangesForMerge(feedback, customerUserId, clock.instant());
        quotes.save(quote);
        transition(quote, quote.revision(), from, QuoteStatus.CHANGES_REQUESTED, quote.customerFeedback(), null,
                quote.respondedAt(), customerUserId);
        notifySales(quote, CustomerActedOnQuote.Action.CHANGES_REQUESTED, quote.sentBy(), quote.respondedAt());
    }

    /**
     * §4.4 as reworked on 18/12 (HOP-DONG-API 6.6): a merge ask is absorbed into a quote not converted by a revision of
     * its pricing request (source MERGE), which goes through routing and costing again; the quote stays as it is -
     * DRAFT, or CHANGES_REQUESTED - until Sales rebase it on the costed revision (6.3). A draft waiting for its price
     * review has the review withdrawn, since its lines are about to change. Locked by the caller (quote, then request).
     *
     * @throws BusinessException 409 {@code QUOTE_MERGE_CONVERT_FIRST} for an accepted quote; 409
     *         {@code QUOTE_MERGE_TARGET_INVALID} with {@code details.reason} for one that takes no merge now
     */
    void readyForMerge(CurrentUser staff, Quote quote, UUID requestId) {
        requireNewWorkFor(quote.customerId());
        Instant now = clock.instant();
        QuoteStatus from = quote.status();
        switch (from) {
            case CHANGES_REQUESTED -> { }
            case DRAFT -> {
                if (quote.priceReviewPending()) {
                    Optional<QuotePriceReviews.Review> waiting = priceReviews.pending(quote.id());
                    quote.withdrawPriceReview();
                    // §10 row 6: the manager sees the review withdrawn and why; the next send asks again.
                    waiting.ifPresent(review -> priceReviews.close(review.id(), QuotePriceReviews.Outcome.WITHDRAWN,
                            staff.userId(), now, "Merged quote request " + requestId));
                    quotes.save(quote);
                }
            }
            case ACCEPTED -> throw new BusinessException(ErrorCode.QUOTE_MERGE_CONVERT_FIRST, ("Quote %s was accepted: "
                    + "convert it, then add the products in a supplementary quote").formatted(quote.quoteNumber()))
                    .localized("refusal.quote.mergeConvertFirst", quote.quoteNumber());
            default -> throw mergeTargetInvalid(quote, from == QuoteStatus.SENT && quote.statusAt(now)
                    == QuoteStatus.EXPIRED ? MergeTargets.EXPIRED : from.name());
        }
        if (quote.pricingRequestId() == null) {
            throw mergeTargetInvalid(quote, "NO_PRICING_REQUEST");
        }
    }

    /**
     * The order {@code base} (a CONVERTED quote) became, read for a supplement request (D16): its lines, its batches and
     * the address it is delivered to.
     */
    com.stockflow.order.internal.domain.Order convertedOrderOf(Quote base) {
        return orderRows.findById(new com.stockflow.order.internal.domain.OrderId(base.convertedOrderId()))
                .orElseThrow(() -> new NotFoundException("order", base.convertedOrderId()));
    }

    /**
     * Audit round 2 Q8: the order was cancelled while a merge ask waited on the quote it came from (the ask goes into
     * the order's supplement, which goes with the order): the system declines it, in Vietnamese, as it does for a quote
     * cancelled or expired (section 4.6). Nothing when none waits; a redelivery finds it decided and changes nothing.
     */
    void declineMergeAsksOfCancelledOrder(UUID orderId, String orderNumber) {
        com.stockflow.design.api.QuoteRequests source = mergeAsks == null ? null : mergeAsks.getIfAvailable();
        if (source == null) {
            return;
        }
        search.quoteConvertedInto(orderId).ifPresent(base -> {
            String reason = java.text.MessageFormat.format(java.util.ResourceBundle.getBundle("i18n.messages",
                    java.util.Locale.forLanguageTag("vi")).getString("merge.declined.orderCancelled"), orderNumber);
            source.pendingMergeAsks(List.of(base)).stream().filter(com.stockflow.design.api.QuoteRequests.MergeAsk::pending)
                    .forEach(ask -> {
                        source.declineMerge(ask.requestId(), reason, null);
                        log.info("Merge ask {} declined: order {} was cancelled", ask.requestId(), orderNumber);
                    });
        });
    }

    /**
     * §6.5: the order was cancelled, so its open supplementary quote goes with it, saying so; a price review it waited
     * on is withdrawn. Nothing when it has none open.
     */
    void cancelOpenSupplement(UUID orderId, String orderNumber, Instant at) {
        quotes.liveSupplementOf(orderId).flatMap(quotes::findByIdForUpdate).ifPresent(supplement -> {
            QuoteStatus from = supplement.status();
            boolean waited = supplement.priceReviewPending();
            String reason = "Order " + orderNumber + " was cancelled";
            if (!supplement.cancelWithOrder(reason)) {
                return;
            }
            if (waited) {
                priceReviews.pending(supplement.id()).ifPresent(review -> priceReviews.close(review.id(),
                        QuotePriceReviews.Outcome.WITHDRAWN, null, at, reason));
            }
            quotes.save(supplement);
            transition(supplement, supplement.revision(), from, QuoteStatus.CANCELLED, reason, null, at, null);
            log.info("Supplementary quote {} cancelled with its order {}", supplement.quoteNumber(), orderNumber);
        });
    }

    /**
     * The price of a line the merge keeps: its tiers as they are, the first one starting at the new cartons when they
     * fall below it - "the price stays, Sales change it" (§4.4 step 5) rather than a line refused under its MOQ.
     */
    private static List<Tier> keptTiers(QuoteLine line, int cartons) {
        List<Tier> tiers = new ArrayList<>();
        for (int i = 0; i < line.tiers().size(); i++) {
            PriceTier tier = line.tiers().get(i);
            int from = i == 0 ? Math.min(tier.minQuantity(), cartons) : tier.minQuantity();
            tiers.add(new Tier(from, tier.unitPrice().amount()));
        }
        return tiers.isEmpty() ? null : tiers;
    }

    static BusinessException mergeTargetInvalid(Quote quote, String reason) {
        return new BusinessException(ErrorCode.QUOTE_MERGE_TARGET_INVALID, "Quote %s takes no more products now (%s)"
                .formatted(quote.quoteNumber(), reason), List.of(), Map.of("reason", reason),
                "refusal.quote.mergeTargetInvalid", quote.quoteNumber());
    }

    /** Derived from the quote, so every conversion attempt of one quote names the same order request. */
    static UUID conversionRequestId(UUID quoteId) {
        return UUID.nameUUIDFromBytes(("quote-conversion:" + quoteId).getBytes(StandardCharsets.UTF_8));
    }

    /** The offer as sent, kept on the SENT history row: what the customer saw at that revision. */
    private String offerJson(Quote quote) {
        Quote.Offer offer = quote.offer();
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("revision", quote.revision());
        document.put("validUntil", offer.validUntil().toString());
        document.put("terms", offer.terms());
        document.put("requestedDeliveryDate",
                offer.requestedDeliveryDate() == null ? null : offer.requestedDeliveryDate().toString());
        document.put("plannedDeliveryBatches", offer.plannedDeliveryBatches());
        document.put("deliveryProvinceCode", offer.deliveryProvinceCode());
        document.put("deliveryProvinceName", offer.deliveryProvinceName());
        // VC-8: the address the customer accepts with this revision; the book entry's id is not the customer's to see.
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address = offer.deliveryAddress();
        if (address != null) {
            Map<String, Object> shown = new LinkedHashMap<>();
            DeliveryAddressView view = addressView(address);
            shown.put("recipientName", view.recipientName());
            shown.put("phone", view.phone());
            shown.put("line1", view.line1());
            shown.put("line2", view.line2());
            shown.put("wardCode", view.wardCode());
            shown.put("wardName", view.wardName());
            shown.put("provinceCode", view.provinceCode());
            shown.put("provinceName", view.provinceName());
            shown.put("countryCode", view.countryCode());
            shown.put("postalCode", view.postalCode());
            shown.put("latitude", view.latitude());
            shown.put("longitude", view.longitude());
            shown.put("geoSource", view.geoSource());
            document.put("deliveryAddress", shown);
        }
        document.put("lines", offer.lines().stream().map(line -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("lineNo", line.lineNo());
            if (line.legacy()) {
                row.put("blankSku", line.sku().code());
                row.put("designSnapshotId", line.designSnapshotId().toString());
                row.put("printSpec", line.printSpec());
                row.put("quantity", line.quantity());
            } else {
                row.put("sku", line.sku().code());
                row.put("uomConversionId", line.uomConversionId().toString());
                row.put("cartons", line.quantity());
                row.put("unitsPerCarton", line.unitsPerCarton());
                row.put("taxClass", line.taxClass());
                row.put("taxRate", line.taxRate());
                if (line.cartonSurcharge() != null) {
                    // Pricing plan section 4: the surcharge per carton and its reason, as the customer read them.
                    row.put("cartonSurchargePerCarton", line.cartonSurcharge().perCarton());
                    row.put("cartonSurchargeReason", line.cartonSurcharge().reason());
                }
                if (line.amendment() != null) {
                    // Audit 2026-12-04 (item 13): what the line did to the order, as sent - a supplement's customer
                    // keeps reading it while Sales revise the supplement.
                    Map<String, Object> amendment = new LinkedHashMap<>();
                    amendment.put("role", line.amendment().role().name());
                    amendment.put("orderLineId", line.amendment().orderLineId() == null ? null
                            : line.amendment().orderLineId().toString());
                    amendment.put("cartonsBefore", line.amendment().cartonsBefore());
                    amendment.put("unitPriceBefore", line.amendment().unitPriceBefore());
                    row.put("amendment", amendment);
                }
            }
            row.put("tiers", line.tiers().stream().map(t -> Map.of("minQuantity", t.minQuantity(),
                    "unitPrice", t.unitPrice().amount())).toList());
            return row;
        }).toList());
        document.put("fees", offer.fees().stream().map(fee -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", fee.kind().name());
            row.put("sku", fee.sku() == null ? null : fee.sku().code());
            row.put("amount", fee.amount() == null ? null : fee.amount().amount());
            row.put("taxClass", fee.taxClass());
            row.put("taxRate", fee.taxRate());
            return row;
        }).toList());
        if (quote.isSupplement()) {
            // Item 13: the order lines the supplement removes, as sent.
            document.put("removals", quote.removals().stream().map(removal -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("orderLineId", removal.orderLineId().toString());
                row.put("sku", removal.sku().code());
                row.put("cartonsBefore", removal.cartonsBefore());
                row.put("unitPriceBefore", removal.unitPriceBefore());
                return row;
            }).toList());
        }
        try {
            return json.writeValueAsString(document);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException("Could not record the offer of quote " + quote.quoteNumber(), impossible);
        }
    }

    private QuoteView view(Quote quote) {
        return view(quote, false);
    }

    /**
     * @param forCustomer read by the customer (portal): a revision Sales reopened and then dropped before sending it
     *                    was never offered - the customer sees the quote end with the offer
     *                    they were last sent, as its SENT history row kept it, not the draft's working terms. Its
     *                    history is the customer's too: no DRAFT row (drawn up, a revision reopened - Sales' working
     *                    steps), no account behind a step, and a reason only where it is the customer's own words
     *                    (CHANGES_REQUESTED); Sales' other reasons - a cancellation's, the order number on CONVERTED -
     *                    are internal
     */
    private QuoteView view(Quote quote, boolean forCustomer) {
        Instant now = clock.instant();
        QuoteSearch.Row row = search.findRow(quote.id()).orElseThrow();
        // The full history stays in `rows`: what the customer is shown of a revising quote is read from it below.
        List<QuoteSearch.Transition> rows = search.history(quote.id());
        // R5-8: who made each step - and who sent the quote and who answered it - by name, for the back office; the
        // customer's copy names no account. One read for every name the view shows.
        // 14 BR-10: the latest submission of the prices to the Sales Manager - staff only.
        Optional<QuotePriceReviews.Review> review = forCustomer ? Optional.empty() : priceReviews.latest(quote.id());
        List<UUID> actors = forCustomer ? List.of() : java.util.stream.Stream.concat(
                        rows.stream().map(QuoteSearch.Transition::changedBy),
                        java.util.stream.Stream.of(quote.sentBy(), quote.respondedBy(),
                                review.map(QuotePriceReviews.Review::submittedBy).orElse(null),
                                review.map(QuotePriceReviews.Review::decidedBy).orElse(null)))
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> names = actors.isEmpty() ? Map.of() : identities.displayNames(actors);
        List<Transition> history = rows.stream()
                .filter(t -> !forCustomer || t.toStatus() != QuoteStatus.DRAFT)
                .map(t -> forCustomer
                        ? new Transition(t.revision(), t.fromStatus(), t.toStatus(),
                                t.toStatus() == QuoteStatus.CHANGES_REQUESTED ? t.reason() : null, t.changedAt(), null)
                        : new Transition(t.revision(), t.fromStatus(), t.toStatus(), t.reason(), t.changedAt(),
                                t.changedBy(), t.changedBy() == null ? null : names.get(t.changedBy())))
                .toList();
        Shown shown = shown(quote, rows, forCustomer);
        Quote.Offer offer = shown.offer();
        int revision = shown.revision();
        QuoteStatus shownStatus = quote.statusAt(now);
        String shownFeedback = quote.customerFeedback();
        Instant shownRespondedAt = quote.respondedAt();
        UUID shownRespondedBy = quote.respondedBy();
        if (shown.revising()) {
            shownStatus = QuoteStatus.CHANGES_REQUESTED;
            // Sales took it back (flow audit §5.3): the customer asked nothing this time - their answer of an earlier
            // revision is not theirs to read as this one's. Sales' reason is revisionNote.
            boolean asked = quote.revisionCause() != Quote.RevisionCause.SALES_WITHDRAWN;
            Optional<QuoteSearch.Transition> answer = !asked ? Optional.empty() : rows.stream()
                    .filter(t -> t.toStatus() == QuoteStatus.CHANGES_REQUESTED).reduce((first, last) -> last);
            shownFeedback = answer.map(QuoteSearch.Transition::reason).orElse(null);
            shownRespondedAt = answer.map(QuoteSearch.Transition::changedAt).orElse(null);
            shownRespondedBy = answer.map(QuoteSearch.Transition::changedBy).orElse(null);
        }
        boolean priced = offer.priced();
        boolean untaxed = untaxed(quote, offer);
        // Whether each SKU may still be quoted (01 BR-04): an accepted quote is cancelled only when one may not. One
        // statement for the whole quote; a legacy line's blank is not asked.
        List<String> skus = offer.lines().stream().filter(line -> !line.legacy()).map(line -> line.sku().code())
                .toList();
        Map<String, Purchasability> verdicts = skus.isEmpty() ? Map.of() : products.purchasability(skus);
        // R5-3: the design each customer SKU was made to, for the whole quote at once.
        Map<String, com.stockflow.design.api.SkuDesign> designs = skus.isEmpty() ? Map.of()
                : skuDesigns.ofSkus(skus.stream().distinct().toList());
        // What each SKU is called - its product and itself - for the whole quote at once; a legacy line's blank too.
        Map<String, LineNames.Names> skuNames = lineNames.of(offer.lines().stream().map(line -> line.sku().code())
                .toList());
        List<LineView> lines = new ArrayList<>();
        for (QuoteLine line : offer.lines()) {
            LineMoney money = money(offer, line, untaxed);
            com.stockflow.design.api.SkuDesign design = line.legacy() ? null : designs.get(line.sku().code());
            LineNames.Names named = LineNames.of(skuNames, line.sku().code());
            lines.add(new LineView(line.id(), line.lineNo(), line.measure().name(), line.sku().code(),
                    line.legacy() ? null : line.quantity(), line.legacy() ? null : line.unitsPerCarton(), line.units(),
                    line.designSnapshotId(), line.printSpec(), line.priced(), line.priced() ? line.moq() : null,
                    line.tiers().stream().map(t -> new Tier(t.minQuantity(), t.unitPrice().amount())).toList(),
                    amount(money.proposedUnitPrice()), amount(money.proposedNet()),
                    line.legacy() ? null : line.acceptedQuantity(), line.acceptedUnits(),
                    line.acceptedUnitPrice() == null ? null : line.acceptedUnitPrice().amount(),
                    amount(money.acceptedNet()), line.taxClass(), line.taxRate(), amount(money.proposedTax()),
                    amount(money.acceptedTax()),
                    line.legacy() ? null : verdicts.get(line.sku().code().strip().toUpperCase(java.util.Locale.ROOT)),
                    design == null ? null : design.name(), design == null ? null : design.previewUrl(),
                    named.productName(), named.variantName(),
                    // VC-2, VC-10: how Sales ship the line is internal - the customer sees one fee line.
                    line.batchCartons(), null,
                    // Pricing plan section 4: the surcharge per carton and why - the customer reads both.
                    com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge()),
                    com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge()),
                    design == null ? null : design.print()));
        }
        Map<String, QuoteLine> surchargedLines = new java.util.HashMap<>();
        offer.lines().stream().filter(line -> line.cartonSurcharge() != null)
                .forEach(line -> surchargedLines.put(line.sku().code(), line));
        List<FeeView> fees = new ArrayList<>();
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            QuoteLine surcharged = fee.kind() == com.stockflow.order.api.FeeKind.CARTON_SURCHARGE && fee.sku() != null
                    ? surchargedLines.get(fee.sku().code()) : null;
            fees.add(new FeeView(fee.id(), fee.kind(), fee.sku() == null ? null : fee.sku().code(), amount(fee.amount()),
                    fee.taxClass(), fee.taxRate(), amount(fee.tax()),
                    surcharged == null ? null : surcharged.cartonSurcharge().reason(),
                    surcharged == null ? null : surcharged.cartonSurcharge().perCarton(),
                    surcharged == null ? null : surcharged.quantity()));
        }
        OfferTotals totals = totals(quote, offer);
        com.stockflow.customer.api.CustomerLabel label = quote.customerId() == null ? null
                : customers.labels(List.of(quote.customerId())).get(quote.customerId());
        Totals proposedView = totals.proposed();
        Totals acceptedView = totals.accepted();
        ConvertedOrder converted = quote.convertedOrderId() == null ? null : orders.findById(quote.convertedOrderId())
                // 17 §5.2: the customer meets the order once its contract is sent, not while it is drafted.
                .filter(o -> !forCustomer || o.status() != com.stockflow.order.api.OrderStatus.DRAFT)
                .map(o -> new ConvertedOrder(o.orderId(), o.orderNumber(), o.status(), o.total().amount()))
                .orElse(null);
        // KE-HOACH 3.8: a rejection's reason is Sales' to read; an approval's note only when the approver showed it.
        PriceReviewView priceReview = review.map(r -> new PriceReviewView(r.id(), r.revision(), r.outcome().name(),
                r.submittedAt(), r.submittedBy(), names.get(r.submittedBy()), r.dueAt(), r.decidedAt(),
                r.decidedBy(), r.decidedBy() == null ? null : names.get(r.decidedBy()),
                r.outcome() == QuotePriceReviews.Outcome.APPROVED && !r.noteToSales() ? null : r.reason(),
                reviewView(priceReviews.decided(r)))).orElse(null);
        // B2.3: the prices against their bands - worked out now on a draft, read from the bands it was sent with after.
        PriceCheckView priceCheck = forCustomer || offer.legacy() ? null : priceCheckView(quote, offer);
        List<PendingMergeAsk> waiting = forCustomer ? List.of() : pendingMergeAsks(quote);
        return new QuoteView(quote.id(), quote.quoteNumber(), quote.customerId(), shownStatus, revision,
                offer.validUntil(), offer.terms(),
                offer.requestedDeliveryDate(), offer.legacy(), lines, fees, priced, proposedView, acceptedView,
                proposedView.total(),
                acceptedView == null ? null : acceptedView.total(),
                quote.sentAt(), quote.sentBy(), shownRespondedAt, shownRespondedBy, shownFeedback,
                quote.cancellationReason(), converted, quote.convertedAt(), history, row.createdAt(), row.createdBy(),
                row.version(), label == null ? null : label.name(), label == null ? null : label.code(),
                forCustomer || quote.sentBy() == null ? null : names.get(quote.sentBy()),
                forCustomer || shownRespondedBy == null ? null : names.get(shownRespondedBy),
                !forCustomer && quote.priceReviewPending(), priceReview, priceCheck, offer.plannedDeliveryBatches(),
                offer.deliveryProvinceCode(), offer.deliveryProvinceName(),
                forCustomer || offer.deliveryAddress() == null ? null : offer.deliveryAddress().addressId(),
                addressView(offer.deliveryAddress()), quote.projectId(),
                quote.projectId() == null ? null : customerDesigns.project(quote.projectId())
                        .map(com.stockflow.design.api.CustomerDesign::name).orElse(null),
                quote.projectId() == null, quote.revisingSentQuote(),
                quote.revisionCause() == null ? null : quote.revisionCause().name(), quote.revisionNote(),
                waiting, supplementView(quote, forCustomer, shown),
                forCustomer ? 0 : quote.isSupplement() ? mergeAsksWaitingOn(quote) : waiting.size(),
                forCustomer || !quote.isSupplement() ? List.of() : baseQuotePendingMergeAsks(quote),
                forCustomer || quote.requotedFrom() == null ? null : new Quotes.RequotedFromView(
                        quote.requotedFrom().quoteId(), quote.requotedFrom().orderId()),
                forCustomer ? null : pricingRequestRef(quote), batchAmounts(quote, offer),
                quote.pricingRequestId() != null);
    }

    /**
     * HOP-DONG-API 6.7: the request the quote was drawn from and, while the quote has not taken it, the newest revision
     * of the same root after it (D12: Sales rebase on it once it is COSTED). Null on a quote of before.
     */
    private PricingRequestRef pricingRequestRef(Quote quote) {
        if (quote.pricingRequestId() == null) {
            return null;
        }
        com.stockflow.order.internal.domain.PricingRequest request = pricingRequests.findById(quote.pricingRequestId())
                .orElse(null);
        if (request == null) {
            return null;
        }
        PendingRevision pending = pricingQueries.revisions(request.rootId()).stream()
                .filter(r -> r.revisionNo() > request.revisionNo() && !"CANCELLED".equals(r.status()))
                .reduce((first, second) -> second)
                .map(r -> new PendingRevision(r.id(), r.revisionNo(), r.status())).orElse(null);
        return new PricingRequestRef(request.id(), request.requestNumber(), request.revisionNo(),
                request.status().name(), pending);
    }

    /**
     * "Giá trị dự kiến theo đợt" (HOP-DONG-API 6.7): per delivery batch, its lines' cartons there at their carton price
     * and surcharge, the plate fees in batch 1, and the VAT of each at its rate - indicative, the payment plan is the
     * contract's. Empty for a quote of before (no request), and while a line or a plate fee is unpriced.
     */
    private List<BatchAmount> batchAmounts(Quote quote, Quote.Offer offer) {
        if (quote.pricingRequestId() == null || offer.legacy() || offer.plannedDeliveryBatches() == null
                || offer.lines().stream().anyMatch(line -> !line.priced() || line.batchCartons() == null)
                || offer.fees().stream().anyMatch(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && !fee.priced())) {
            return List.of();
        }
        com.stockflow.order.internal.domain.PricingRequest request = pricingRequests.findById(quote.pricingRequestId())
                .orElse(null);
        int batches = offer.plannedDeliveryBatches();
        List<BatchAmount> amounts = new ArrayList<>();
        for (int k = 0; k < batches; k++) {
            int cartons = 0;
            int units = 0;
            BigDecimal goods = BigDecimal.ZERO;
            BigDecimal surcharge = BigDecimal.ZERO;
            BigDecimal tax = BigDecimal.ZERO;
            List<BatchLine> lines = new ArrayList<>();
            for (QuoteLine line : offer.lines()) {
                int here = k < line.batchCartons().size() ? line.batchCartons().get(k) : 0;
                BigDecimal cartonPrice = line.priceFor(line.quantity()).amount()
                        .multiply(BigDecimal.valueOf(line.unitsPerCarton()));
                BigDecimal lineGoods = cartonPrice.multiply(BigDecimal.valueOf(here));
                BigDecimal perCarton = com.stockflow.order.internal.domain.CartonSurcharge
                        .perCartonOf(line.cartonSurcharge());
                BigDecimal lineSurcharge = perCarton == null ? BigDecimal.ZERO
                        : perCarton.multiply(BigDecimal.valueOf(here));
                com.stockflow.common.domain.Money lineTax = line.taxOf(new com.stockflow.common.domain.Money(
                        lineGoods.add(lineSurcharge), com.stockflow.common.domain.Money.VND));
                tax = tax.add(lineTax == null ? BigDecimal.ZERO : lineTax.amount());
                cartons += here;
                units += here * line.unitsPerCarton();
                goods = goods.add(lineGoods);
                surcharge = surcharge.add(lineSurcharge);
                lines.add(new BatchLine(line.lineNo(), line.sku().code(), here, cartonPrice, lineGoods));
            }
            BigDecimal plateFees = BigDecimal.ZERO;
            if (k == 0) {
                for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
                    if (fee.kind() != com.stockflow.order.api.FeeKind.PLATE_FEE) {
                        continue;
                    }
                    plateFees = plateFees.add(fee.amount().amount());
                    if (fee.taxRate() != null) {
                        tax = tax.add(com.stockflow.order.internal.domain.Vat.of(fee.amount(), fee.taxRate()).amount());
                    }
                }
            }
            amounts.add(new BatchAmount(k + 1, batchDate(request, k), cartons, units, goods, surcharge, plateFees, tax,
                    goods.add(surcharge).add(plateFees).add(tax), lines));
        }
        return amounts;
    }

    /** The request's date for batch {@code k} (0-based), if it named one: its dates, or its one date for one batch. */
    private static LocalDate batchDate(com.stockflow.order.internal.domain.PricingRequest request, int k) {
        if (request == null) {
            return null;
        }
        if (request.deliveryDates() != null && k < request.deliveryDates().size()) {
            return request.deliveryDates().get(k);
        }
        return k == 0 && request.batchCount() == 1 ? request.requestedDeliveryDate() : null;
    }

    /**
     * Audit Q2: on a supplement, the merge asks waiting on its base quote - where the customer asked (§6.3) - with what
     * the absorb and decline endpoints name: the base quote and its version. Each line's cartons now are the
     * supplement's, where the ask's lines go. Sales' view only.
     */
    private List<Quotes.BaseQuotePendingMergeAsk> baseQuotePendingMergeAsks(Quote supplement) {
        com.stockflow.design.api.QuoteRequests source = mergeAsks == null ? null : mergeAsks.getIfAvailable();
        if (source == null || supplement.projectId() == null) {
            return List.of();
        }
        UUID baseId = supplement.supplement().baseQuoteId();
        List<com.stockflow.design.api.QuoteRequests.MergeAsk> asks = source.pendingMergeAsks(List.of(baseId));
        if (asks.isEmpty()) {
            return List.of();
        }
        QuoteSearch.Row base = search.findRow(baseId).orElse(null);
        if (base == null) {
            return List.of();
        }
        Map<String, Integer> onQuote = new java.util.HashMap<>();
        supplement.offer().lines().forEach(line -> onQuote.merge(line.sku().code(), line.quantity(), Integer::sum));
        return asks.stream().map(ask -> new Quotes.BaseQuotePendingMergeAsk(ask.requestId(), baseId,
                base.quoteNumber(), base.version(), ask.requestedAt(), ask.deliveryAddressId(),
                ask.deliveryAddressLabel(), ask.desiredDeliveryDate(), ask.lines().stream()
                .map(line -> new PendingMergeLine(line.designId(), line.designName(), line.customerSku(),
                        line.cartons(), line.onExisting(), line.customerSku() == null ? null
                        : onQuote.get(new Sku(line.customerSku()).code()))).toList(), ask.desiredDeliveryDates()))
                .toList();
    }

    /**
     * Flow audit 2026-12-03 §6.2: the line's cartons per batch travel to the order line only when they are the cartons
     * accepted. Acceptance takes the proposed count, so they always are today; a split of another count would be a
     * plan for cartons nobody ordered, and the order line refuses it (ck_order_line_batch_cartons).
     */
    private static List<Integer> splitOfAccepted(com.stockflow.order.internal.domain.QuoteLine line) {
        List<Integer> split = line.batchCartons();
        return split == null || line.acceptedQuantity() == null
                || split.stream().mapToLong(Integer::longValue).sum() != line.acceptedQuantity() ? null : split;
    }

    /** §4.4: the merge asks waiting on the quote, with each line's cartons on the quote now; Sales' view only. */
    private List<PendingMergeAsk> pendingMergeAsks(Quote quote) {
        com.stockflow.design.api.QuoteRequests source = mergeAsks == null ? null : mergeAsks.getIfAvailable();
        if (source == null || quote.projectId() == null) {
            return List.of();
        }
        Map<String, Integer> onQuote = new java.util.HashMap<>();
        quote.offer().lines().forEach(line -> onQuote.merge(line.sku().code(), line.quantity(), Integer::sum));
        return source.pendingMergeAsks(List.of(quote.id())).stream().map(ask -> new PendingMergeAsk(ask.requestId(),
                ask.requestedAt(), ask.deliveryAddressId(), ask.deliveryAddressLabel(), ask.desiredDeliveryDate(),
                ask.lines().stream().map(line -> new PendingMergeLine(line.designId(), line.designName(),
                        line.customerSku(), line.cartons(), line.onExisting(), line.customerSku() == null ? null
                        : onQuote.get(new Sku(line.customerSku()).code()))).toList(), ask.desiredDeliveryDates()))
                .toList();
    }

    /**
     * Audit round 2 Q7: a quote is not sent while a merge ask waits on it - on a supplement, on the quote it amends,
     * where the customer asked. Sent, the customer would get a quote without the lines they asked for, and the ask
     * would still wait; Sales merge the ask or decline it first.
     *
     * <p>Owner decision 2026-12-04 (Q7): the Sales Manager does not approve the prices either while one waits, since
     * approving sends the quote - without the goods the customer just asked to add, past the block above. Sales absorb
     * the ask (which withdraws the review) or decline it, then send again; rejecting the prices and withdrawing the
     * review stay open. A review is never opened with an ask waiting: {@link #send} checks this before the price check.
     *
     * @param approving the refusal is to the Sales Manager's approval, not to Sales' send: its message says what to do
     * @throws BusinessException 409 {@code QUOTE_MERGE_ASK_PENDING}, {@code details.pendingMergeAsks} the count
     */
    private void requireNoMergeAskWaiting(Quote quote, boolean approving) {
        int waiting = mergeAsksWaitingOn(quote);
        if (waiting == 0) {
            return;
        }
        // Audit Q2: on a supplement whose asks wait on its base quote, the refusal names the base quote, where they are
        // absorbed or declined (the supplement's baseQuotePendingMergeAsks lists them).
        com.stockflow.design.api.QuoteRequests source = mergeAsks.getIfAvailable();
        UUID baseId = quote.isSupplement() ? quote.supplement().baseQuoteId() : null;
        if (baseId != null && source != null && !source.pendingMergeAsks(List.of(baseId)).isEmpty()) {
            String baseNumber = search.findRow(baseId).map(QuoteSearch.Row::quoteNumber).orElse(quote.quoteNumber());
            throw new BusinessException(ErrorCode.QUOTE_MERGE_ASK_PENDING, ("Supplementary quote %s: %d merge ask(s) "
                    + "wait on its base quote %s: merge or decline them before %s").formatted(quote.quoteNumber(),
                    waiting, baseNumber, approving ? "approving its prices" : "sending"), List.of(),
                    Map.of("pendingMergeAsks", waiting, "baseQuoteId", baseId.toString(),
                            "baseQuoteNumber", baseNumber),
                    approving ? "refusal.quote.mergeAskPendingOnBaseApproval" : "refusal.quote.mergeAskPendingOnBase",
                    quote.quoteNumber(), baseNumber);
        }
        throw new BusinessException(ErrorCode.QUOTE_MERGE_ASK_PENDING, ("Quote %s has %d merge ask(s) waiting: "
                + "merge or decline them before %s").formatted(quote.quoteNumber(), waiting,
                approving ? "approving its prices" : "sending"), List.of(),
                Map.of("pendingMergeAsks", waiting), approving ? "refusal.quote.mergeAskPendingApproval"
                : "refusal.quote.mergeAskPending", quote.quoteNumber());
    }

    /**
     * The merge asks waiting where they stop the quote being sent: on the quote, and on a supplement's base quote,
     * which an ask into an unsigned order names (flow audit 2026-12-03 §6.3). 0 for a quote with no project.
     */
    private int mergeAsksWaitingOn(Quote quote) {
        com.stockflow.design.api.QuoteRequests source = mergeAsks == null ? null : mergeAsks.getIfAvailable();
        if (source == null || quote.projectId() == null) {
            return 0;
        }
        List<UUID> asked = quote.isSupplement() ? List.of(quote.id(), quote.supplement().baseQuoteId())
                : List.of(quote.id());
        return source.pendingMergeAsks(asked).size();
    }

    /** The merge asks waiting on each of {@code quoteIds} that has one, read in one statement; for a list page. */
    private Map<UUID, Integer> mergeAsksWaiting(List<UUID> quoteIds) {
        com.stockflow.design.api.QuoteRequests source = mergeAsks == null ? null : mergeAsks.getIfAvailable();
        if (source == null || quoteIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> waiting = new java.util.HashMap<>();
        source.pendingMergeAsks(quoteIds).forEach(ask -> waiting.merge(ask.quoteId(), 1, Integer::sum));
        return waiting;
    }

    /** The design module's merge asks, read lazily: the design module reads this one's deals in turn. */
    private org.springframework.beans.factory.ObjectProvider<com.stockflow.design.api.QuoteRequests> mergeAsks;

    @org.springframework.beans.factory.annotation.Autowired
    void mergeAsks(org.springframework.beans.factory.ObjectProvider<com.stockflow.design.api.QuoteRequests> requests) {
        this.mergeAsks = requests;
    }

    // ---- supplementary quotes (flow audit 2026-12-03 §6) ------------------------------------------------------------

    /**
     * Pricing plan section 4: line {@code index}'s surcharge per carton with its reason, as Sales wrote it; null for none.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} on {@code lines[index].cartonSurcharge...}
     */
    private static com.stockflow.order.internal.domain.CartonSurcharge cartonSurcharge(int index, Line line) {
        try {
            return com.stockflow.order.internal.domain.CartonSurcharge.ofNullable(line.cartonSurchargePerCarton(),
                    line.cartonSurchargeReason());
        } catch (BusinessException refused) {
            boolean amount = line.cartonSurchargePerCarton() == null || line.cartonSurchargeReason() != null
                    && !line.cartonSurchargeReason().isBlank();
            String field = "lines[" + index + "]." + (amount ? "cartonSurchargePerCarton" : "cartonSurchargeReason");
            String key = amount ? "refusal.quote.cartonSurchargeAmount" : "refusal.quote.cartonSurchargeReason";
            Object argument = amount ? com.stockflow.order.internal.domain.CartonSurcharge.MAX_PER_CARTON
                    .toPlainString() : com.stockflow.order.internal.domain.CartonSurcharge.MAX_REASON;
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, refused.getMessage(),
                    List.of(FieldError.localized(field, refused.getMessage(), null, key, argument)))
                    .localized(key, argument);
        }
    }

    /** Pricing plan section 3: a plate fee's own VAT percent as Sales typed it - 0 up to 100, two decimals at most. */
    private static BigDecimal plateRate(String field, BigDecimal rate, List<FieldError> errors) {
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(100)) >= 0
                || rate.stripTrailingZeros().scale() > 2) {
            errors.add(FieldError.localized(field + ".taxRate", "a VAT percent from 0 up to 100, two decimals at most",
                    "Range", "refusal.plateFee.taxRate"));
            return null;
        }
        return rate;
    }

    /** The orders supplements amend, and what applies them; set after construction, as the merge asks are. */
    private com.stockflow.order.internal.domain.OrderRepository orderRows;
    private org.springframework.beans.factory.ObjectProvider<SupplementApplication> supplementApplication;
    private com.stockflow.order.internal.domain.OrderAmendments amendments;

    @org.springframework.beans.factory.annotation.Autowired
    void supplements(com.stockflow.order.internal.domain.OrderRepository orderRows,
                     org.springframework.beans.factory.ObjectProvider<SupplementApplication> application,
                     com.stockflow.order.internal.domain.OrderAmendments amendments) {
        this.orderRows = orderRows;
        this.supplementApplication = application;
        this.amendments = amendments;
    }

    /**
     * §6.3: opens the supplementary quote of the order {@code base} became - or answers the one open already, or the one
     * {@code requestId} opened before. Locks the order (L2: base quote, then the order): the order's state is judged,
     * and the next {@code -BSn} drawn, under it.
     */
    QuoteView openSupplement(CurrentUser user, UUID baseQuoteId, UUID requestId, Instant validUntil,
                             UUID pricingRequestId) {
        ScopeGuards.requireBackOffice(user);
        Objects.requireNonNull(requestId, "requestId");
        // Audit round 2 Q11: the base quote is locked first, as absorbing a merge ask does (base, then supplement) -
        // a supplement's id names its base read unlocked, so no path locks a supplement before its base.
        UUID named = Objects.requireNonNull(baseQuoteId, "baseQuoteId");
        UUID baseId = quotes.findById(named).filter(Quote::isSupplement).map(q -> q.supplement().baseQuoteId())
                .orElse(named);
        Quote base = lockVisible(user, baseId);
        if (!baseId.equals(named)) {
            requireVisible(user, quotes.findById(named).orElseThrow(() -> new NotFoundException("quote", named)));
        }
        ownership.requireMayActFor(user, base.customerId());
        quotes.lockRequest(requestId);
        Optional<Quote> earlier = quotes.findByRequestId(requestId);
        if (earlier.isPresent()) {
            if (!earlier.get().isSupplement() || !earlier.get().supplement().baseQuoteId().equals(base.id())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            return view(earlier.get());
        }
        if (base.projectId() == null) {
            throw new BusinessException(ErrorCode.QUOTE_LEGACY_NO_MERGE, "Quote %s predates projects: it takes no "
                    .formatted(base.quoteNumber()) + "supplement").localized("refusal.quote.legacyNoMerge",
                    base.quoteNumber());
        }
        if (base.status() != QuoteStatus.CONVERTED) {
            throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_NOT_ALLOWED, ("Quote %s is %s: a supplementary quote "
                    + "amends the order a quote became").formatted(base.quoteNumber(), base.status()), List.of(),
                    Map.of("reason", "QUOTE_NOT_CONVERTED"), "refusal.quote.supplementNotAllowed.QUOTE_NOT_CONVERTED",
                    base.quoteNumber());
        }
        com.stockflow.order.internal.domain.Order order = orderRows.findByIdForUpdate(
                new com.stockflow.order.internal.domain.OrderId(base.convertedOrderId()))
                .orElseThrow(() -> new NotFoundException("order", null));
        com.stockflow.order.internal.domain.SupplementRules.requireAmendable(order, contractStatusOf(base.id()));
        Optional<UUID> open = quotes.liveSupplementOf(order.id().value());
        if (open.isPresent()) {
            return view(quotes.findById(open.get()).orElseThrow());   // one live supplement per order
        }
        requireNewWorkFor(base.customerId());
        // D16 (quote rework 18/12): the added and changed lines are a COSTED SUPPLEMENT request's of this order, priced
        // from its own sheets; the rest of the order is kept as it stands. Lock order: base, order, then the request.
        com.stockflow.order.internal.domain.PricingRequest request = pricingRequests.findForUpdate(
                Objects.requireNonNull(pricingRequestId, "pricingRequestId"))
                .orElseThrow(() -> new NotFoundException("pricing-request", pricingRequestId));
        Quote.Offer current = base.offer();
        Instant until = validUntil != null ? validUntil : clock.instant().plus(DEFAULT_VALIDITY);
        // Audit round 2 Q2: the batches the order is split into now (a supplement applied before may have changed
        // them), not the base quote's.
        Draft fromRequest = new Draft(until, current.terms(), request.lines().stream()
                .map(line -> new Line(line.sku(), line.cartons(), List.of(), true, line.batchCartons(), null, null,
                        line.amendsOrderLineId()))
                .toList(), current.requestedDeliveryDate(), List.of(),
                batchesOf(order, current.plannedDeliveryBatches()), current.deliveryProvinceCode(),
                current.deliveryProvinceName(), null, null, List.of());
        SupplementOffer drawn = supplementOffer(base.customerId(), base.projectId(), order, current, fromRequest,
                base.quoteNumber(), false, request);
        Quote supplement = Quote.openSupplement(Identifiers.newId(), base, quotes.nextSupplementNumber(base.id()),
                requestId, request, drawn.offer(), ownership.ownerAtDrawingUp(base.customerId()));
        quotes.save(supplement);
        request.quoted(clock.instant());
        pricingRequests.save(request);
        transition(supplement, 1, null, QuoteStatus.DRAFT, base.quoteNumber(), null, clock.instant(), user.userId());
        log.info("Supplementary quote {} opened for order {}", supplement.quoteNumber(), order.orderNumber());
        tellSalesSigningWaits(order, base, supplement);
        return view(supplement);
    }

    /**
     * Audit C2: the order's contract is out with the customer (SENT) and a supplement they cannot see yet has just been
     * opened - the customer's sign button goes away, and the portal says the company is adjusting the order. Whoever
     * looks after the customer is told at once, not only when the customer tries to sign: the same notice, once per
     * supplement ({@code supplement-blocks-signing:<id>}), so a later attempt to sign adds no second one.
     */
    private void tellSalesSigningWaits(com.stockflow.order.internal.domain.Order order, Quote base, Quote supplement) {
        SalesFollowUpService told = salesFollowUps == null ? null : salesFollowUps.getIfAvailable();
        if (told == null || supplement.sentAt() != null
                || contractStatusOf(base.id()) != com.stockflow.order.internal.domain.SalesContractStatus.SENT) {
            return;
        }
        told.supplementBlocksSigning(order.id().value(), order.orderNumber().value(), order.customerId(),
                supplement.id(), supplement.quoteNumber());
    }

    /** Whoever looks after the customer, told what keeps a contract from being signed (C2); set after construction. */
    private org.springframework.beans.factory.ObjectProvider<SalesFollowUpService> salesFollowUps;

    @org.springframework.beans.factory.annotation.Autowired
    void salesFollowUps(org.springframework.beans.factory.ObjectProvider<SalesFollowUpService> followUps) {
        this.salesFollowUps = followUps;
    }

    /**
     * Audit round 2 Q2: the number of delivery batches the order is split into now - every line's split has it - or
     * {@code fallback} when the lines do not agree (or keep no split). A supplement applied before may have changed the
     * base quote's number; opening the next one from the base would drop that split.
     */
    static Integer batchesOf(com.stockflow.order.internal.domain.Order order, Integer fallback) {
        java.util.Set<Integer> sizes = order.lines().stream()
                .map(com.stockflow.order.internal.domain.OrderLine::batchCartons).filter(Objects::nonNull)
                .map(List::size).collect(java.util.stream.Collectors.toSet());
        return sizes.size() == 1 ? sizes.iterator().next() : fallback;
    }

    /**
     * Audit round 2 Q2: the address the order is to be delivered to, as a quote keeps it - the quote's own snapshot
     * (with its book entry) while the order still has that address, else the order's, with no book entry: the order
     * keeps the snapshot of an address changed since, not the entry it was taken from.
     */
    static com.stockflow.order.internal.domain.QuoteDeliveryAddress standingAddress(
            com.stockflow.order.internal.domain.Order order,
            com.stockflow.order.internal.domain.QuoteDeliveryAddress quoted) {
        com.stockflow.order.internal.domain.OrderAddressSnapshot at = order.shippingAddress();
        if (at == null || quoted != null && sameAddress(quoted, at.recipientName(), at.phone(), at.line1(),
                at.line2(), at.wardCode(), at.provinceCode())) {
            return quoted;
        }
        try {
            return new com.stockflow.order.internal.domain.QuoteDeliveryAddress(null, at.recipientName(), at.phone(),
                    at.line1(), at.line2(), at.wardCode(), at.wardName(), at.provinceCode(), at.provinceName(),
                    at.countryCode(), at.postalCode(), at.geo());
        } catch (BusinessException incomplete) {
            return quoted;   // an order address a quote could not keep (a legacy order): the quote's stays
        }
    }

    private static boolean sameAddress(com.stockflow.order.internal.domain.QuoteDeliveryAddress a,
                                       String recipientName, String phone, String line1, String line2,
                                       String wardCode, String provinceCode) {
        return Objects.equals(a.recipientName(), cleanText(recipientName)) && Objects.equals(a.phone(), cleanText(phone))
                && Objects.equals(a.line1(), cleanText(line1)) && Objects.equals(a.line2(), cleanText(line2))
                && Objects.equals(a.wardCode(), cleanText(wardCode))
                && Objects.equals(a.provinceCode(), cleanText(provinceCode));
    }

    private static String cleanText(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * Flow audit section 4.3 step 3, audit round 2 Q2: whether a merge ask for the address {@code askedKey} (the zero
     * UUID for none) fits the quote. A quote not yet converted compares its book entry; a converted one the order's
     * address as it is now - its book entry while unchanged, else the entry asked for, field by field, since the order
     * keeps no entry.
     *
     * @return {@link com.stockflow.order.internal.domain.MergeTargets#OTHER_ADDRESS}, or null when they agree
     */
    String mergeAddressRefusal(Quote quote, UUID askedKey) {
        com.stockflow.order.internal.domain.QuoteDeliveryAddress quoted = quote.offer() == null ? null
                : quote.offer().deliveryAddress();
        com.stockflow.order.internal.domain.QuoteDeliveryAddress standing = quoted;
        if (quoted != null && quote.status() == QuoteStatus.CONVERTED && quote.convertedOrderId() != null
                && orderRows != null) {
            standing = orderRows.findById(new com.stockflow.order.internal.domain.OrderId(quote.convertedOrderId()))
                    .map(order -> standingAddress(order, quoted)).orElse(quoted);
        }
        if (standing == null || standing.addressId() != null) {
            return com.stockflow.order.internal.domain.MergeTargets.address(
                    standing == null ? null : standing.addressId(), askedKey);
        }
        if (askedKey == null || new UUID(0L, 0L).equals(askedKey)) {
            return com.stockflow.order.internal.domain.MergeTargets.OTHER_ADDRESS;
        }
        try {
            com.stockflow.order.internal.domain.QuoteDeliveryAddress asked =
                    quoteAddress(addresses.snapshot(quote.customerId(), askedKey));
            return sameAddress(standing, asked.recipientName(), asked.phone(), asked.line1(), asked.line2(),
                    asked.wardCode(), asked.provinceCode()) ? null
                    : com.stockflow.order.internal.domain.MergeTargets.OTHER_ADDRESS;
        } catch (BusinessException gone) {
            return com.stockflow.order.internal.domain.MergeTargets.OTHER_ADDRESS;
        }
    }

    /** The status of the live contract of the order {@code baseQuoteId} became; null when it has none. */
    private com.stockflow.order.internal.domain.SalesContractStatus contractStatusOf(UUID baseQuoteId) {
        return search.orderOfQuote(baseQuoteId).map(QuoteSearch.OrderOfQuote::contractStatus)
                .map(com.stockflow.order.internal.domain.SalesContractStatus::valueOf).orElse(null);
    }

    /** §6.3, §6.4: the supplement's order may still be amended - asked again at each step, since it may have moved. */
    private com.stockflow.order.internal.domain.Order requireAmendable(Quote supplement) {
        com.stockflow.order.internal.domain.Order order = orderRows.findById(
                new com.stockflow.order.internal.domain.OrderId(supplement.supplement().amendsOrderId()))
                .orElseThrow(() -> new NotFoundException("order", supplement.supplement().amendsOrderId()));
        com.stockflow.order.internal.domain.SupplementRules.requireAmendable(order,
                contractStatusOf(supplement.supplement().baseQuoteId()));
        return order;
    }

    /** A supplement's draft revised (§6.3): the whole order after the change, and what it removes. */
    private void reviseSupplement(Quote quote, Draft draft) {
        com.stockflow.order.internal.domain.Order order = requireAmendable(quote);
        Quote.Offer current = quote.offer();
        Draft given = new Draft(draft.validUntil(), draft.terms(), draft.lines() == null ? List.of() : draft.lines(),
                draft.requestedDeliveryDate() != null ? draft.requestedDeliveryDate() : current.requestedDeliveryDate(),
                draft.fees(), draft.plannedDeliveryBatches() != null ? draft.plannedDeliveryBatches()
                : current.plannedDeliveryBatches(), current.deliveryProvinceCode(), current.deliveryProvinceName(),
                null, draft.originWarehouseId() != null ? draft.originWarehouseId() : current.originWarehouseId(),
                draft.removedOrderLineIds());
        SupplementOffer drawn = supplementOffer(quote.customerId(), quote.projectId(), order, current, given,
                quote.quoteNumber(), requestOf(quote));
        quote.reviseSupplement(drawn.offer(), drawn.removals());
    }

    /** A supplement's offer and the order lines it removes. */
    private record SupplementOffer(Quote.Offer offer,
                                   List<com.stockflow.order.internal.domain.QuoteLineRemoval> removals) { }

    /**
     * §6.1, §6.3: the offer of a supplement - the order after the change, line by line: an order line left alone as KEEP
     * (its cartons, its price of one piece as one break from 1, its surcharge and, while the number of batches holds,
     * its split), one Sales changed as CHANGE (its price the old one unless Sales gave another), a SKU added as ADD,
     * built and checked as any draft's lines are. The fee lines: the order's plate fees for what it keeps or changes -
     * agreed already, never priced again - an added SKU's as a new quote's, and the shipping fee over every line. The
     * address is the order's as the quote kept it; it is not chosen again.
     */
    private SupplementOffer supplementOffer(UUID customerId, UUID projectId,
                                            com.stockflow.order.internal.domain.Order order, Quote.Offer current,
                                            Draft draft, String quoteNumber,
                                            com.stockflow.order.internal.domain.PricingRequest request) {
        return supplementOffer(customerId, projectId, order, current, draft, quoteNumber, false, request);
    }

    /** {@code merging}: a merge ask drawn in, whose plate fees the rule may now refuse (SOAT-CODE-8 #4). */
    private SupplementOffer supplementOffer(UUID customerId, UUID projectId,
                                            com.stockflow.order.internal.domain.Order order, Quote.Offer current,
                                            Draft draft, String quoteNumber, boolean merging,
                                            com.stockflow.order.internal.domain.PricingRequest request) {
        List<Line> asked = draft.lines();
        com.stockflow.order.internal.domain.SupplementRules.Plan plan =
                com.stockflow.order.internal.domain.SupplementRules.plan(quoteNumber, order.lines(), asked.stream()
                        .map(l -> new com.stockflow.order.internal.domain.SupplementRules.Asked(l.sku(),
                                l.amendsOrderLineId())).toList(), draft.removedOrderLineIds());
        int batches = draft.plannedDeliveryBatches() == null ? 1 : draft.plannedDeliveryBatches();
        Map<UUID, Integer> changedAt = new java.util.HashMap<>();
        for (int i = 0; i < asked.size(); i++) {
            if (plan.amended().get(i) != null) {
                changedAt.put(plan.amended().get(i).id(), i);
            }
        }
        java.util.Set<UUID> removed = new java.util.HashSet<>();
        plan.removed().forEach(line -> removed.add(line.id()));
        List<Line> combined = new ArrayList<>();
        List<QuoteLine.Amendment> roles = new ArrayList<>();
        java.util.Set<String> amendedSkus = new java.util.HashSet<>();
        for (com.stockflow.order.internal.domain.OrderLine line : order.lines()) {
            if (removed.contains(line.id())) {
                continue;
            }
            BigDecimal price = line.unitPrice().amount();
            List<Tier> agreed = List.of(new Tier(1, price));
            QuoteLine.Amendment was = new QuoteLine.Amendment(QuoteLine.LineRole.CHANGE, line.id(), line.cartons(), price);
            amendedSkus.add(line.sku().code());
            Integer at = changedAt.get(line.id());
            if (at == null) {
                List<Integer> split = line.batchCartons() != null && line.batchCartons().size() == batches
                        ? line.batchCartons() : null;
                combined.add(new Line(line.sku().code(), line.cartons(), agreed, false, split,
                        line.shippingSurchargePerCarton(), null, null,
                        com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge()),
                        com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge())));
                roles.add(new QuoteLine.Amendment(QuoteLine.LineRole.KEEP, line.id(), line.cartons(), price));
                continue;
            }
            Line change = asked.get(at);
            boolean priced = change.cartonPrice() != null || change.tiers() != null && !change.tiers().isEmpty();
            // Pricing plan section 4: a changed line keeps the surcharge agreed unless Sales write another; a surcharge
            // of 0 written on a changed line removes the one agreed (audit round 2 item 8) - null keeps it.
            boolean newSurcharge = change.cartonSurchargePerCarton() != null;
            boolean dropSurcharge = newSurcharge && change.cartonSurchargePerCarton().signum() == 0;
            // One price at the line's cartons (§1.5): the agreed price of one piece, unless Sales gave another.
            combined.add(new Line(line.sku().code(), change.cartons(), priced ? change.tiers()
                    : List.of(new Tier(change.cartons(), price)), false,
                    change.batchCartons(), change.shippingSurchargePerCarton() != null
                    ? change.shippingSurchargePerCarton() : line.shippingSurchargePerCarton(), change.cartonPrice(),
                    null, dropSurcharge ? null : newSurcharge ? change.cartonSurchargePerCarton()
                    : com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge()),
                    dropSurcharge ? null : newSurcharge ? change.cartonSurchargeReason()
                    : com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge())));
            roles.add(was);
        }
        java.util.Set<String> added = new java.util.HashSet<>();
        for (int i = 0; i < asked.size(); i++) {
            if (plan.amended().get(i) == null) {
                Line add = asked.get(i);
                combined.add(new Line(add.sku(), add.cartons(), add.tiers(), add.unpricedWithoutOwnPrice(),
                        add.batchCartons(), add.shippingSurchargePerCarton(), add.cartonPrice(), null,
                        add.cartonSurchargePerCarton(), add.cartonSurchargeReason()));
                roles.add(QuoteLine.Amendment.added());
                added.add(new Sku(add.sku()).code());
            }
        }
        // Only an added SKU's plate fee is Sales' to write; the shipping fee is the lines' (VC-1).
        List<Fee> fees = draft.fees().stream().filter(fee -> fee != null
                && fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                && added.contains(new Sku(fee.sku()).code())).toList();
        // The day the customer asked for, kept from the quote - unless it has passed since: a supplement asks none then.
        LocalDate asked0 = draft.requestedDeliveryDate();
        LocalDate requested = asked0 != null && asked0.isBefore(today()) ? null : asked0;
        // Audit round 2 Q2 (design section 6.3 "address snapshot from the order"): the order's address as it is now -
        // Sales may have changed it on the DRAFT order since the quote was accepted.
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address =
                standingAddress(order, current.deliveryAddress());
        String provinceCode = address != null ? address.provinceCode() : current.deliveryProvinceCode();
        String provinceName = address != null ? address.provinceName() : current.deliveryProvinceName();
        Quote.Offer built = offer(customerId, projectId, new Draft(
                draft.validUntil() != null ? draft.validUntil() : current.validUntil(), draft.terms(), combined,
                requested, fees, batches, provinceCode, provinceName, null, draft.originWarehouseId()),
                PlateFeeScope.editing(current, added, merging, plates.givenBackOn(order.id().value(), amendedSkus)),
                request);
        List<QuoteLine> kept = new ArrayList<>(built.lines());
        for (int i = 0; i < kept.size(); i++) {
            QuoteLine line = kept.get(i);
            QuoteLine.Amendment role = roles.get(i);
            // An order line the SUPPLEMENT request names is a change by definition (D16): it stays CHANGE while Sales
            // have not priced it yet, or change only its price or its surcharge - folded back to KEEP it would leave
            // the request's line off the quote. Any other line sent back unchanged is folded back, as before.
            UUID changedLine = role.orderLineId();
            boolean named = request != null && changedLine != null && request.lines().stream()
                    .anyMatch(requestLine -> changedLine.equals(requestLine.amendsOrderLineId()));
            if (!named && role.role() == QuoteLine.LineRole.CHANGE
                    && !com.stockflow.order.internal.domain.SupplementRules.changes(
                    order.findLine(role.orderLineId()).orElseThrow(), line.quantity(),
                    line.shownPriceFor(line.quantity()).amount(), line.shippingSurchargePerCarton(),
                    line.cartonSurcharge())) {
                role = new QuoteLine.Amendment(QuoteLine.LineRole.KEEP, role.orderLineId(), role.cartonsBefore(),
                        role.unitPriceBefore());   // written back as it is: the form sends the whole order back
            }
            if (role.role() == QuoteLine.LineRole.KEEP) {
                line = asOrdered(line, order.findLine(role.orderLineId()).orElseThrow());
                kept.set(i, line);
            }
            line.amending(role);
        }
        // The order's plate fees for what it keeps or changes, as agreed; an added SKU's as drawn; the shipping fee.
        List<com.stockflow.order.internal.domain.QuoteFee> carried = new ArrayList<>();
        Map<String, com.stockflow.product.api.TaxClass> classes = products.taxClassesOf(order.fees().stream()
                .filter(fee -> fee.sku() != null).map(fee -> fee.sku().code()).toList());
        // QUYET-DINH-16-12 C6 (SOAT-CODE-13 N1): the plate fee line of a SKU no longer on the order goes only when the
        // order keeps no making it pays for: one a SKU the order keeps still prints with keeps the fee whole, moved to
        // that SKU (the fee stays); one made already for the order refuses the supplement - the order owes it for good; one not made
        // is given back when the supplement is applied (SupplementApplication).
        java.util.Set<String> onLines = new java.util.HashSet<>();
        built.lines().forEach(l -> onLines.add(l.sku().code()));
        java.util.Set<String> feeSkusOff = new java.util.TreeSet<>();
        order.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                && !onLines.contains(fee.sku().code())).forEach(fee -> feeSkusOff.add(fee.sku().code()));
        // SOAT-CODE-14 M1: only a SKU the order had and keeps keeps a making; one the supplement adds is judged by the
        // rule on its own line (its own fee pays for a making given back here: PlateFeeScope.givenBack).
        Map<String, PlateFees.Removal> removal = feeSkusOff.isEmpty() ? Map.of()
                : plates.feesOnRemoval(order.id().value(), feeSkusOff, amendedSkus);
        for (String sku : feeSkusOff) {
            if (removal.get(sku) == PlateFees.Removal.MADE) {
                throw PlateSetService.platesMade(quoteNumber, sku, null);
            }
        }
        Map<String, com.stockflow.order.internal.domain.OrderFee> moved = new java.util.TreeMap<>();
        for (com.stockflow.order.internal.domain.OrderFee fee : order.fees()) {
            if (fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                    && onLines.contains(fee.sku().code())) {
                com.stockflow.product.api.TaxClass taxClass = classes.get(fee.sku().code());
                carried.add(new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(), fee.kind(),
                        fee.sku(), fee.amount(), fee.taxRate() == null ? null : taxClass == null
                        ? com.stockflow.order.internal.domain.TaxRates.STANDARD : taxClass.name(), fee.taxRate()));
            } else if (fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && fee.sku() != null
                    && removal.get(fee.sku().code()) == PlateFees.Removal.KEEP) {
                moved.put(fee.sku().code(), fee);
            }
        }
        // The fee stays with a making the order still prints with, but a plate fee is a SKU's on the quote (14 BR-17,
        // check_quote_plate_fee): it moves whole to a SKU the order had and keeps that prints with that making
        // (SOAT-CODE-14 M1: never one the supplement adds), at its own VAT (M5) - onto a SKU with no plate fee line of
        // its own first, else added to such a line at the same class and rate; two fees are never summed at one rate.
        for (Map.Entry<String, com.stockflow.order.internal.domain.OrderFee> entry : moved.entrySet()) {
            com.stockflow.order.internal.domain.OrderFee fee = entry.getValue();
            com.stockflow.product.api.TaxClass removedClass = classes.get(entry.getKey());
            String taxClass = fee.taxRate() == null ? null : removedClass == null
                    ? com.stockflow.order.internal.domain.TaxRates.STANDARD : removedClass.name();
            List<String> keepers = plates.keepersOf(order.id().value(), entry.getKey(), amendedSkus);
            String target = null;
            com.stockflow.order.internal.domain.QuoteFee into = null;
            for (String keeper : keepers) {
                com.stockflow.order.internal.domain.QuoteFee own = carried.stream()
                        .filter(f -> f.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                                && f.sku().code().equals(keeper)).findFirst().orElse(null);
                if (own == null) {
                    target = keeper;
                    into = null;
                    break;
                }
                if (target == null && Objects.equals(own.taxClass(), taxClass)
                        && (own.taxRate() == null ? fee.taxRate() == null
                        : fee.taxRate() != null && own.taxRate().compareTo(fee.taxRate()) == 0)) {
                    target = keeper;
                    into = own;
                }
            }
            if (target == null) {
                throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_PLATE_FEE_MOVE, ("Supplement %s: the plate fee "
                        + "of %s stays with plates the order still prints, but no SKU it keeps can take it at its own "
                        + "VAT; keep %s on the order").formatted(quoteNumber, entry.getKey(), entry.getKey()),
                        List.of(), Map.of("sku", entry.getKey(), "keepers", keepers),
                        "refusal.quote.supplementPlateFeeMove", quoteNumber, entry.getKey());
            }
            if (into != null) {
                carried.set(carried.indexOf(into), new com.stockflow.order.internal.domain.QuoteFee(into.id(),
                        into.kind(), into.sku(), into.amount().plus(fee.amount()), into.taxClass(), into.taxRate()));
            } else {
                carried.add(new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(),
                        com.stockflow.order.api.FeeKind.PLATE_FEE, new Sku(target), fee.amount(), taxClass,
                        fee.taxRate()));
            }
        }
        java.util.Set<String> feesKept = new java.util.HashSet<>();
        carried.forEach(fee -> feesKept.add(fee.sku().code()));
        // A SKU added back keeps the order's plate fee line, which still pays for its making (N1): no second one.
        built.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE
                || fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE && added.contains(fee.sku().code())
                        && !feesKept.contains(fee.sku().code()))
                .forEach(carried::add);
        // Pricing plan section 4: the surcharges of the lines as they will be - a KEEP line at the order line's rate.
        carried.addAll(Quote.Offer.derivedCartonSurcharges(kept));
        Quote.Offer offer = new Quote.Offer(built.validUntil(), built.terms(), built.requestedDeliveryDate(),
                kept, carried, built.plannedDeliveryBatches(), provinceCode, provinceName, address,
                built.originWarehouseId());
        List<com.stockflow.order.internal.domain.QuoteLineRemoval> removals = plan.removed().stream()
                .map(line -> new com.stockflow.order.internal.domain.QuoteLineRemoval(Identifiers.newId(), line.id(),
                        line.sku(), line.cartons(), line.unitPrice().amount())).toList();
        return new SupplementOffer(offer, removals);
    }

    /**
     * §6.3: a KEEP line is the order's line as agreed - its carton (unit and pieces per carton) and its VAT rate the
     * order line's, not the catalogue's of today. Built as a draft's line is, it would take the variant's carton and the
     * class's rate now: a carton changed since the order would turn the same cartons into another number of pieces and
     * another total, and a supplement that changes nothing of the line would change what it costs. The retired unit a
     * KEEP line may so carry is allowed by {@code ordering.check_line_carton_unit} (V20270301000900) for exactly the
     * unit of the order line it keeps.
     */
    static QuoteLine asOrdered(QuoteLine built, com.stockflow.order.internal.domain.OrderLine ordered) {
        if (ordered.uomConversionId() == null || ordered.unitsPerCarton() == null) {
            return built;   // a legacy order line keeps no carton: nothing to copy
        }
        boolean sameRate = ordered.taxRate() == null || built.taxRate() != null
                && built.taxRate().compareTo(ordered.taxRate()) == 0;
        if (ordered.uomConversionId().equals(built.uomConversionId())
                && ordered.unitsPerCarton() == built.unitsPerCarton() && sameRate) {
            return built;
        }
        java.math.BigDecimal rate = ordered.taxRate() != null ? ordered.taxRate() : built.taxRate();
        String taxClass = rate == null ? null : built.taxClass() != null ? built.taxClass()
                : com.stockflow.order.internal.domain.TaxRates.STANDARD;
        return QuoteLine.carton(built.id(), built.lineNo(), built.sku(), ordered.uomConversionId(),
                ordered.unitsPerCarton(), built.quantity(), built.tiers(), built.acceptedQuantity(),
                built.acceptedUnitPrice(), taxClass, rate, built.batchCartons(), built.shippingSurchargePerCarton())
                .withCartonSurcharge(built.cartonSurcharge());
    }

    private static BigDecimal surchargePerCarton(QuoteLine line) {
        return com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge());
    }

    private static String surchargeReason(QuoteLine line) {
        return com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge());
    }

    /** §6: what the view says of a supplement, or of the supplements applied to a standard quote's order. */
    private SupplementView supplementView(Quote quote, boolean forCustomer) {
        return supplementView(quote, forCustomer, new Shown(quote.offer(), quote.revision(), false));
    }

    /**
     * Item 13: of a supplement, the lines and removals of the offer the reader is shown - for a customer reading a
     * revision Sales reopened, the offer last sent (its roles, and its removals when the sent row kept them), never
     * the working draft's.
     */
    private SupplementView supplementView(Quote quote, boolean forCustomer, Shown shown) {
        if (!quote.isSupplement()) {
            if (quote.convertedOrderId() == null || amendments == null) {
                return null;
            }
            List<AmendmentView> applied = amendments.of(quote.convertedOrderId()).stream()
                    .map(a -> new AmendmentView(a.supplementQuoteId(), a.quoteNumber(), a.contractRevision(),
                            a.totalBefore(), a.totalAfter(), a.appliedAt())).toList();
            return applied.isEmpty() ? null : new SupplementView(Quote.Kind.STANDARD.name(), null, null, null,
                    List.of(), List.of(), null, null, applied, null, null);
        }
        Quote.Supplement what = quote.supplement();
        Optional<com.stockflow.order.internal.domain.Order> order = orderRows == null ? Optional.empty()
                : orderRows.findById(new com.stockflow.order.internal.domain.OrderId(what.amendsOrderId()));
        // An offer sent before item 13 kept no role: its lines are read from the quote as before.
        Quote.Offer roles = shown.offer().lines().stream().anyMatch(line -> line.amendment() != null)
                ? shown.offer() : quote.offer();
        List<SupplementLine> lines = roles.lines().stream().filter(line -> line.amendment() != null)
                .map(line -> new SupplementLine(line.id(), line.sku().code(), line.amendment().role().name(),
                        line.amendment().orderLineId(), line.amendment().cartonsBefore(),
                        line.amendment().unitPriceBefore())).toList();
        java.util.Set<String> plated = new java.util.HashSet<>();
        order.ifPresent(o -> o.fees().stream().filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE
                && fee.sku() != null).forEach(fee -> plated.add(fee.sku().code())));
        List<SupplementRemoval> removals = sentRemovals(quote, shown.sentDocument()).orElse(quote.removals()).stream()
                .map(r -> new SupplementRemoval(r.orderLineId(), r.sku().code(), r.cartonsBefore(),
                        r.unitPriceBefore(), plated.contains(r.sku().code()))).toList();
        BigDecimal shippingBefore = order.flatMap(o -> o.fees().stream()
                .filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE).findFirst())
                .map(fee -> fee.amount().amount()).orElse(null);
        // 17 §5.2: the customer meets the order once its contract is sent - as the base quote's convertedOrderNumber.
        String orderNumber = order.filter(o -> !(forCustomer
                        && o.status() == com.stockflow.order.api.OrderStatus.DRAFT))
                .map(o -> o.orderNumber().value()).orElse(null);
        String baseNumber = search.findRow(what.baseQuoteId()).map(QuoteSearch.Row::quoteNumber).orElse(null);
        return new SupplementView(Quote.Kind.SUPPLEMENT.name(), what.baseQuoteId(), what.amendsOrderId(),
                what.number(), lines, removals, order.map(o -> o.total().amount()).orElse(null), shippingBefore,
                List.of(), orderNumber, baseNumber);
    }

    /**
     * The offer a reader is shown of a quote, at which revision, and whether it is a revision being written;
     * {@code sentDocument}, the SENT history row's offer when that is what is shown (the customer), else null.
     */
    private record Shown(Quote.Offer offer, int revision, boolean revising, String sentDocument) {

        Shown(Quote.Offer offer, int revision, boolean revising) {
            this(offer, revision, revising, null);
        }
    }

    /**
     * Item 13: the order lines a supplement removes as its SENT history row kept them; empty when that offer kept none
     * (sent before the removals were recorded with it), and the caller reads the quote's own.
     */
    private Optional<List<com.stockflow.order.internal.domain.QuoteLineRemoval>> sentRemovals(Quote quote,
                                                                                              String document) {
        if (document == null) {
            return Optional.empty();
        }
        try {
            JsonNode removals = json.readTree(document).path("removals");
            if (!removals.isArray()) {
                return Optional.empty();
            }
            List<com.stockflow.order.internal.domain.QuoteLineRemoval> found = new ArrayList<>();
            for (JsonNode removal : removals) {
                UUID orderLineId = UUID.fromString(removal.path("orderLineId").asText());
                found.add(new com.stockflow.order.internal.domain.QuoteLineRemoval(UUID.nameUUIDFromBytes(
                        ("quote-removal:" + quote.id() + ":" + orderLineId).getBytes(StandardCharsets.UTF_8)),
                        orderLineId, new Sku(removal.path("sku").asText()), removal.path("cartonsBefore").asInt(),
                        removal.path("unitPriceBefore").decimalValue()));
            }
            return Optional.of(found);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable offer on the history of quote " + quote.quoteNumber(), e);
        }
    }

    /**
     * What {@link #view} - and a list row - shows of the quote's offer: the stored one, except to the customer reading a
     * revision Sales reopened (being written, or dropped before it was sent), who keeps the offer last sent, as its SENT
     * history row kept it. {@code rows} is the quote's history, oldest first; not read for the back office.
     */
    private Shown shown(Quote quote, List<QuoteSearch.Transition> rows, boolean forCustomer) {
        if (!forCustomer) {
            return new Shown(quote.offer(), quote.revision(), false);
        }
        Quote.Offer offer = quote.offer();
        int revision = quote.revision();
        boolean neverOffered = quote.status() == QuoteStatus.CANCELLED && rows.stream()
                .filter(t -> t.toStatus() == QuoteStatus.CANCELLED).reduce((first, last) -> last)
                .map(t -> t.fromStatus() == QuoteStatus.DRAFT).orElse(false);
        Optional<QuoteSearch.Transition> lastSent = rows.stream()
                .filter(t -> t.toStatus() == QuoteStatus.SENT && t.offer() != null).reduce((first, last) -> last);
        // A revision being written is not shown either: the customer keeps the offer they asked to change, as asked.
        boolean revising = quote.revisingSentQuote();
        if ((neverOffered || revising) && lastSent.isPresent()) {
            offer = sentOffer(quote, lastSent.get().offer());
            revision = lastSent.get().revision();
            return new Shown(offer, revision, revising, lastSent.get().offer());
        }
        return new Shown(offer, revision, revising);
    }

    /**
     * 4B-3: a legacy quote predates VAT: its lines' tax is 0 by definition, not unknown. So is an offer sent before
     * 4B-3: a quote is never sent with a line missing its rate since, so a line without one on a quote past DRAFT was
     * offered, accepted and placed without VAT. Only a draft's missing rate is unknown.
     */
    private static boolean untaxed(Quote quote, Quote.Offer offer) {
        return offer.legacy() || quote.status() != QuoteStatus.DRAFT
                && offer.lines().stream().anyMatch(line -> line.taxRate() == null);
    }

    /** One line's money at the proposed and at the accepted cartons; a part not known is null. */
    private record LineMoney(com.stockflow.common.domain.Money proposedUnitPrice,
                             com.stockflow.common.domain.Money proposedNet,
                             com.stockflow.common.domain.Money proposedTax,
                             com.stockflow.common.domain.Money acceptedNet,
                             com.stockflow.common.domain.Money acceptedTax) {
    }

    private static LineMoney money(Quote.Offer offer, QuoteLine line, boolean untaxed) {
        com.stockflow.common.domain.Money acceptedNet = line.acceptedQuantity() == null ? null
                : line.total(line.acceptedQuantity(), line.acceptedUnitPrice());
        com.stockflow.common.domain.Money acceptedTax = acceptedNet == null ? null
                : untaxed ? com.stockflow.common.domain.Money.vnd(0) : line.taxOf(acceptedNet);
        com.stockflow.common.domain.Money proposed = !line.priced() ? null
                : line.shownPriceFor(offer.proposedQuantity(line.sku().code()));
        com.stockflow.common.domain.Money proposedNet = proposed == null ? null : line.total(line.quantity(), proposed);
        com.stockflow.common.domain.Money proposedTax = proposedNet == null ? null
                : untaxed ? com.stockflow.common.domain.Money.vnd(0) : line.taxOf(proposedNet);
        return new LineMoney(proposed, proposedNet, proposedTax, acceptedNet, acceptedTax);
    }

    /** @param accepted null until every line has its accepted cartons */
    private record OfferTotals(Totals proposed, Totals accepted) {
    }

    /**
     * The offer added up line by line (14 BR-09), at the proposed and at the accepted cartons: what the quote's view and
     * its list row both show, from one place, so the two cannot drift apart.
     */
    private static OfferTotals totals(Quote quote, Quote.Offer offer) {
        boolean untaxed = untaxed(quote, offer);
        TotalsBuilder proposed = new TotalsBuilder();
        TotalsBuilder accepted = new TotalsBuilder();
        for (QuoteLine line : offer.lines()) {
            LineMoney money = money(offer, line, untaxed);
            proposed.goods(money.proposedNet(), money.proposedTax());
            accepted.goods(money.acceptedNet(), money.acceptedTax());
        }
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            proposed.fee(fee.amount(), fee.tax());
            accepted.fee(fee.amount(), fee.tax());
        }
        boolean allAccepted = !offer.lines().isEmpty()
                && offer.lines().stream().allMatch(line -> line.acceptedQuantity() != null);
        return new OfferTotals(proposed.build(), allAccepted ? accepted.build() : null);
    }

    /** The offer as {@link #offerJson} kept it when it was sent; its lines keep their ids where the quote still has them. */
    private Quote.Offer sentOffer(Quote quote, String document) {
        try {
            JsonNode sent = json.readTree(document);
            Map<Integer, UUID> ids = new LinkedHashMap<>();
            quote.offer().lines().forEach(line -> ids.put(line.lineNo(), line.id()));
            List<QuoteLine> lines = new ArrayList<>();
            for (JsonNode line : sent.path("lines")) {
                int lineNo = line.path("lineNo").asInt();
                List<PriceTier> tiers = new ArrayList<>();
                for (JsonNode tier : line.path("tiers")) {
                    tiers.add(PriceTier.of(tier.path("minQuantity").asInt(), tier.path("unitPrice").decimalValue()));
                }
                UUID id = ids.getOrDefault(lineNo, UUID.nameUUIDFromBytes(("quote-line:" + quote.id() + ":" + lineNo)
                        .getBytes(StandardCharsets.UTF_8)));
                // A carton line names its SKU; a line sent before 4B-2 its blank and design (QD-16).
                lines.add(line.path("sku").isTextual()
                        ? QuoteLine.carton(id, lineNo, new Sku(line.path("sku").asText()),
                                UUID.fromString(line.path("uomConversionId").asText()),
                                line.path("unitsPerCarton").asInt(), line.path("cartons").asInt(), tiers, null, null,
                                textOrNull(line.path("taxClass")),
                                line.path("taxRate").isNumber() ? line.path("taxRate").decimalValue() : null)
                                .withCartonSurcharge(line.path("cartonSurchargePerCarton").isNumber()
                                        ? new com.stockflow.order.internal.domain.CartonSurcharge(
                                                line.path("cartonSurchargePerCarton").decimalValue(),
                                                textOrNull(line.path("cartonSurchargeReason"))) : null)
                        : QuoteLine.legacy(id, lineNo, new Sku(line.path("blankSku").asText()),
                                UUID.fromString(line.path("designSnapshotId").asText()),
                                textOrNull(line.path("printSpec")), line.path("quantity").asInt(), tiers, null, null));
                JsonNode amendment = line.path("amendment");
                if (amendment.isObject()) {
                    // Item 13: a supplement's line as sent; an offer sent before kept no role.
                    lines.getLast().amending(new QuoteLine.Amendment(
                            QuoteLine.LineRole.valueOf(amendment.path("role").asText()),
                            amendment.path("orderLineId").isTextual()
                                    ? UUID.fromString(amendment.path("orderLineId").asText()) : null,
                            amendment.path("cartonsBefore").isNumber() ? amendment.path("cartonsBefore").asInt() : null,
                            amendment.path("unitPriceBefore").isNumber()
                                    ? amendment.path("unitPriceBefore").decimalValue() : null));
                }
            }
            // 4B-3: the fee lines as sent; an offer sent before had none.
            List<com.stockflow.order.internal.domain.QuoteFee> fees = new ArrayList<>();
            for (JsonNode fee : sent.path("fees")) {
                fees.add(new com.stockflow.order.internal.domain.QuoteFee(UUID.nameUUIDFromBytes(("quote-fee:"
                        + quote.id() + ":" + fee.path("kind").asText() + ":" + fee.path("sku").asText())
                        .getBytes(StandardCharsets.UTF_8)),
                        com.stockflow.order.api.FeeKind.valueOf(fee.path("kind").asText()),
                        fee.path("sku").isTextual() ? new Sku(fee.path("sku").asText()) : null,
                        fee.path("amount").isNumber() ? new com.stockflow.common.domain.Money(
                                fee.path("amount").decimalValue(), com.stockflow.common.domain.Money.VND) : null,
                        textOrNull(fee.path("taxClass")),
                        fee.path("taxRate").isNumber() ? fee.path("taxRate").decimalValue() : null));
            }
            // An offer sent before 4B-10 also kept its paymentTerm and depositPercent: no longer read.
            return new Quote.Offer(Instant.parse(sent.path("validUntil").asText()),
                    textOrNull(sent.path("terms")),
                    sent.path("requestedDeliveryDate").isTextual()
                            ? LocalDate.parse(sent.path("requestedDeliveryDate").asText()) : null,
                    lines, fees,
                    // QF: an offer sent before the delivery plan existed has none.
                    sent.path("plannedDeliveryBatches").isNumber() ? sent.path("plannedDeliveryBatches").asInt() : null,
                    textOrNull(sent.path("deliveryProvinceCode")), textOrNull(sent.path("deliveryProvinceName")),
                    // VC-8: an offer sent before the address existed has none.
                    sentAddress(sent.path("deliveryAddress")), null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable offer on the history of quote " + quote.quoteNumber(), e);
        }
    }

    /** The address as {@link #offerJson} kept it; null when the offer had none. */
    private static com.stockflow.order.internal.domain.QuoteDeliveryAddress sentAddress(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        com.stockflow.common.domain.GeoPoint geo = com.stockflow.common.domain.GeoPoint.ofNullable(
                node.path("latitude").isNumber() ? node.path("latitude").decimalValue() : null,
                node.path("longitude").isNumber() ? node.path("longitude").decimalValue() : null,
                textOrNull(node.path("geoSource")));
        return new com.stockflow.order.internal.domain.QuoteDeliveryAddress(null, textOrNull(node.path("recipientName")),
                textOrNull(node.path("phone")), textOrNull(node.path("line1")), textOrNull(node.path("line2")),
                textOrNull(node.path("wardCode")), textOrNull(node.path("wardName")),
                textOrNull(node.path("provinceCode")), textOrNull(node.path("provinceName")),
                textOrNull(node.path("countryCode")), textOrNull(node.path("postalCode")), geo);
    }

    private static DeliveryAddressView addressView(com.stockflow.order.internal.domain.QuoteDeliveryAddress address) {
        return address == null ? null : new DeliveryAddressView(address.recipientName(), address.phone(),
                address.line1(), address.line2(), address.wardCode(), address.wardName(), address.provinceCode(),
                address.provinceName(), address.countryCode(), address.postalCode(),
                com.stockflow.common.domain.GeoPoint.latitudeOf(address.geo()),
                com.stockflow.common.domain.GeoPoint.longitudeOf(address.geo()),
                com.stockflow.common.domain.GeoPoint.sourceOf(address.geo()));
    }

    private static BigDecimal amount(com.stockflow.common.domain.Money money) {
        return money == null ? null : money.amount();
    }

    /**
     * Adds an offer up line by line (14 BR-09): the goods, the fees, the VAT of each - a part left unknown (a line not
     * priced, a fee not priced, a rate missing) leaves that part and the total null.
     */
    private static final class TotalsBuilder {
        private BigDecimal subtotal = BigDecimal.ZERO;
        private BigDecimal fees = BigDecimal.ZERO;
        private BigDecimal tax = BigDecimal.ZERO;

        void goods(com.stockflow.common.domain.Money net, com.stockflow.common.domain.Money vat) {
            subtotal = add(subtotal, net);
            tax = add(tax, vat);
        }

        void fee(com.stockflow.common.domain.Money amount, com.stockflow.common.domain.Money vat) {
            fees = add(fees, amount);
            tax = add(tax, vat);
        }

        private static BigDecimal add(BigDecimal sum, com.stockflow.common.domain.Money part) {
            return sum == null || part == null ? null : sum.add(part.amount());
        }

        Totals build() {
            BigDecimal total = subtotal == null || fees == null || tax == null ? null : subtotal.add(fees).add(tax);
            return new Totals(subtotal, fees, tax, total);
        }
    }

    private static String textOrNull(JsonNode node) {
        return node.isTextual() ? node.asText() : null;
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
    }
}
