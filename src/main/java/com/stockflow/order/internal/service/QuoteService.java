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
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuotePriceCheck;
import com.stockflow.order.internal.domain.QuotePriceReviews;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.QuoteSearch;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import com.stockflow.catalog.api.CatalogService;
import com.stockflow.contracts.CustomerActedOnQuote;
import org.springframework.context.ApplicationEventPublisher;
import com.stockflow.catalog.api.PriceSchedule;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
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
 * the SKU's one carton unit, its pieces per carton fixed on the line. A line starts from the customer's own price for
 * the SKU, else from the standard price of the variant the SKU was drawn on (13 BR-04 as changed on 2026-11-26), read at
 * the quote's cartons of it; Sales enters the tiers when there is neither. A quote drafted before on blanks and designs
 * is kept to read (QD-16): it is not sent, accepted or converted, and an accepted one may be cancelled for that
 * alone.</p>
 *
 * <p><b>Prices the Sales Manager approves</b> (14 BR-10 as changed on 2026-11-26, replacing decision D-1's alert after
 * the send): sending measures every price break against its reference ({@link QuotePriceCheck}); a quote with a break
 * more than {@code stockflow.order.quote.price-approval-percent} below it, or with no reference, stays a DRAFT waiting
 * for the Sales Manager ({@code ordering.quote_price_review}), locked until approved - sent at once, as the Sales account
 * that asked - rejected or withdrawn. Whoever asked does not decide. The customer, who never sees a draft, sees nothing
 * of it.</p>
 *
 * <p><b>VAT and fee lines</b> (4B-3; kltn-docs 14 BR-09, BR-17, BR-20, BR-21): every line copies its product's tax
 * class and that class's rate with its price; a SKU produced for the first time gets a plate-fee line the system adds
 * and Sales prices. A quote is sent once every line is priced and taxed and every fee line has its amount. The totals -
 * goods, fees, VAT, the total with it - are read line by line, each line's VAT rounded to the dong, and the order the
 * quote becomes keeps all of it.</p>
 *
 * <p><b>The shipping fee from the vehicle budget</b> (shipping fee plan 2026-12-01, VC-1 - VC-16): a quote names where
 * its goods go - one of the customer's SHIPPING addresses, snapshotted (VC-7) - the warehouse they are expected to leave
 * from (VC-9), and each line's cartons per delivery batch (VC-10). Sales estimate the budget of those batches
 * ({@link QuoteShippingBudgetService}) and set a surcharge per carton on each line (VC-2); the one SHIPPING_FEE line
 * (STANDARD rate, D31) is the sum of surcharge x cartons, computed here on every save and never typed beside them
 * (VC-1). A quote is sent only with its address, warehouse, surcharges and a budget estimated for exactly its offer;
 * the send keeps that budget (VC-14) and each line's budget per carton, which the order copies at conversion (VC-11).
 * The customer accepts the address with the offer (VC-8) and exactly the cartons offered (VC-16); the order is delivered
 * to that address, never to a default one.</p>
 */
@Service
@Transactional
class QuoteService implements Quotes {

    private static final Logger log = LoggerFactory.getLogger(QuoteService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final SortWhitelist SORT = SortWhitelist
            .of("createdAt", "validUntil", "quoteNumber", "status")
            .withDefault("createdAt", Sort.Direction.DESC);

    private final CatalogService catalog;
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
    private final com.stockflow.order.internal.domain.SkuProductionHistory production;
    private final com.stockflow.design.api.SkuDesigns skuDesigns;
    private final com.stockflow.identity.api.IdentityService identities;
    private final LineNames lineNames;
    private final QuotePriceReviews priceReviews;
    /** 14 BR-10: how far below its reference, in percent, a price break may be before the quote waits for approval. */
    private final BigDecimal priceApprovalPercent;
    /** 14 BR-25, BR-26: who may work on a customer's quotes, and whose customer it is when one is drawn up. */
    private final CustomerOwnership ownership;
    /**
     * VC-14, HOP-DONG-API §1.8: the shipping budget kept for each revision sent. Required since the budget: the estimate
     * used to be advice that never stopped an offer, but each carton's budget now travels to the order and its trucks
     * (VC-11), so a send that cannot record its snapshot fails.
     */
    private final QuoteShippingSnapshots shippingSnapshots;
    /** VC-9: the origin warehouse must be one in use, and is named on the quote. */
    private final com.stockflow.warehouse.api.WarehouseService warehouses;

    QuoteService(QuoteRepository quotes, QuoteSearch search, CustomerService customers,
                 UomConversionService units, QuotedOrders quotedOrders, OrderService orders, ObjectMapper json,
                 Clock clock, CatalogService catalog, ApplicationEventPublisher events, ProductService products,
                 com.stockflow.product.api.CustomerSkus customerSkus,
                 com.stockflow.order.internal.domain.TaxRates taxRates,
                 com.stockflow.order.internal.domain.SkuProductionHistory production,
                 com.stockflow.design.api.SkuDesigns skuDesigns,
                 com.stockflow.identity.api.IdentityService identities, LineNames lineNames,
                 QuotePriceReviews priceReviews,
                 @org.springframework.beans.factory.annotation.Value(
                         "${stockflow.order.quote.price-approval-percent:10}") BigDecimal priceApprovalPercent,
                 CustomerOwnership ownership, QuoteShippingSnapshots shippingSnapshots,
                 com.stockflow.warehouse.api.WarehouseService warehouses) {
        if (priceApprovalPercent == null || priceApprovalPercent.signum() < 0
                || priceApprovalPercent.compareTo(BigDecimal.valueOf(100)) >= 0) {
            throw new IllegalArgumentException("stockflow.order.quote.price-approval-percent must be in [0, 100)");
        }
        this.priceReviews = priceReviews;
        this.priceApprovalPercent = priceApprovalPercent;
        this.ownership = ownership;
        this.shippingSnapshots = shippingSnapshots;
        this.warehouses = warehouses;
        this.lineNames = lineNames;
        this.skuDesigns = skuDesigns;
        this.identities = identities;
        this.customerSkus = customerSkus;
        this.taxRates = taxRates;
        this.production = production;
        this.events = events;
        this.products = products;
        this.catalog = catalog;
        this.quotes = quotes;
        this.search = search;
        this.customers = customers;
        this.units = units;
        this.quotedOrders = quotedOrders;
        this.orders = orders;
        this.json = json;
        this.clock = clock;
    }

    @Override
    @Auditable(action = AuditAction.CREATE, resourceType = "quote", resourceId = "#result?.id()")
    public QuoteView create(CurrentUser user, Create command) {
        ScopeGuards.requireBackOffice(user);
        Objects.requireNonNull(command.requestId(), "requestId");
        UUID customerId = Objects.requireNonNull(command.customerId(), "customerId");
        quotes.lockRequest(command.requestId());
        Optional<Quote> earlier = quotes.findByRequestId(command.requestId());
        if (earlier.isPresent()) {
            if (!earlier.get().customerId().equals(customerId)) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            return view(earlier.get());
        }
        requireNewWorkFor(customerId);
        // 14 BR-25: the owner, their cover, a manager - or anyone while the customer has no active owner. Drawing the
        // quote up claims nobody (D43).
        ownership.requireMayActFor(user, customerId);
        Quote.Offer offer = offer(customerId, command.draft());
        requireActiveSkus(null, offer);
        Quote quote = Quote.draft(Identifiers.newId(), quotes.nextNumber(today()), command.requestId(), customerId, offer,
                ownership.ownerAtDrawingUp(customerId));
        quotes.save(quote);
        transition(quote,1, null, QuoteStatus.DRAFT, null, null, clock.instant(), user.userId());
        log.info("Quote {} drafted for customer {} ({} line(s))", quote.quoteNumber(), customerId, offer.lines().size());
        return view(quote);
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
                    orderShown ? com.stockflow.order.api.OrderStatus.valueOf(order.status()) : null);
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
                validUntilBefore(criteria.validUntilTo()));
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
                    first == null ? null : design != null && design.name() != null ? design.name() : first.sku().code()));
        }
        return summaries;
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
        return backOffice(user, quoteId, version, quote -> {
            Quote.Offer offer = offer(quote.customerId(), draft);
            requireActiveSkus(quote.quoteNumber(), offer);
            quote.revise(offer);
        }, null);
    }

    @Override
    @Auditable(action = AuditAction.TRANSITION, resourceType = "quote", resourceId = "#quoteId")
    public QuoteView send(CurrentUser user, UUID quoteId, long version) {
        ScopeGuards.requireBackOffice(user);
        Quote quote = lock(user, quoteId, version);
        ownership.requireMayActFor(user, quote.customerId());
        requireCustomerSkus(quote, "sent");
        requireNewWorkFor(quote.customerId());
        requireActiveSkus(quote.quoteNumber(), quote.offer());
        requirePlateFees(quote);
        // VC-2, VC-7, VC-9, VC-14: a quote that could not be sent does not reach the Sales Manager either.
        requireFreightReady(quote, clock.instant());
        // 14 BR-10: priced too far below its reference, or with none, the quote waits for the Sales Manager instead.
        QuotePriceCheck.Result check = priceCheck(quote.customerId(), quote.offer());
        if (check.needsApproval()) {
            Instant now = clock.instant();
            quote.submitForPriceReview(user.userId(), now);
            quotes.save(quote);
            QuotePriceReviews.Review review = priceReviews.open(quote.id(), quote.revision(), check.thresholdPercent(),
                    linesJson(check), user.userId(), now);
            events.publishEvent(new QuotePriceReviewRequested(quote.id(), quote.quoteNumber(), quote.revision(),
                    review.id(), user.userId(), (int) check.lines().stream().filter(QuotePriceCheck.LineCheck::needsApproval)
                    .count()));
            log.info("Quote {} revision {} waits for its prices to be approved", quote.quoteNumber(), quote.revision());
            return view(quote);
        }
        QuoteStatus from = quote.status();
        quote.send(user.userId(), clock.instant());
        recordShippingSnapshot(quote);
        quotes.save(quote);
        transition(quote,quote.revision(), from, QuoteStatus.SENT, null, offerJson(quote),
                quote.sentAt(), user.userId());
        log.info("Quote {} revision {} sent", quote.quoteNumber(), quote.revision());
        return view(quote);
    }

    /**
     * 14 BR-10: checked again as a send is - the customer still active, every SKU still the customer's and quotable, the
     * plate fees right, the validity still ahead - since any of it may have changed while the quote waited; then sent,
     * as the Sales account that asked.
     */
    @Override
    @Auditable(action = AuditAction.APPROVE, resourceType = "quote-price", resourceId = "#quoteId")
    public QuoteView approvePrice(CurrentUser user, UUID quoteId, long version, String note) {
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
        requireCustomerSkus(quote, "sent");
        requireNewWorkFor(quote.customerId());
        requireActiveSkus(quote.quoteNumber(), quote.offer());
        requirePlateFees(quote);
        Instant now = clock.instant();
        requireFreightReady(quote, now);
        quote.approvePrice(review.submittedBy(), now);
        recordShippingSnapshot(quote);
        quotes.save(quote);
        priceReviews.close(review.id(), QuotePriceReviews.Outcome.APPROVED, user.userId(), now, text);
        // The history row names the approver; the move is told as the Sales account's, who sent it for approval and
        // follows it with the customer - the chat card goes out in their name (sentBy), not the approver's.
        quotes.recordTransition(quote.id(), quote.revision(), QuoteStatus.DRAFT, QuoteStatus.SENT, null,
                offerJson(quote), now, user.userId());
        events.publishEvent(new com.stockflow.contracts.QuoteStatusChanged(quote.id(), quote.quoteNumber(),
                quote.customerId(), quote.revision(), QuoteStatus.DRAFT.name(), QuoteStatus.SENT.name(),
                review.submittedBy(), now));
        events.publishEvent(new QuotePriceReviewDecided(quote.id(), quote.quoteNumber(), quote.revision(), review.id(),
                QuotePriceReviews.Outcome.APPROVED.name(), review.submittedBy(), user.userId(), text));
        log.info("Quote {} revision {}: prices approved, sent", quote.quoteNumber(), quote.revision());
        return view(quote);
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
        }, reason);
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
        // (14 §4.2 step 7, BR-08), with the budget of one carton as the revision was sent (VC-11). The SKU is the
        // design (12 §4.5), so no design snapshot travels with the line.
        List<PlaceOrderCommand.Line> lines = quote.offer().lines().stream()
                .map(line -> new PlaceOrderCommand.Line(line.sku(), line.acceptedUnits(), line.acceptedUnitPrice(),
                        null, quote.offer().requestedDeliveryDate(), new PlaceOrderCommand.Carton(
                                line.uomConversionId(), line.acceptedQuantity(), line.unitsPerCarton()),
                        line.taxRate()))
                .toList();
        // 4B-3: the fee lines and every rate as the quote fixed them (14 BR-06, BR-21).
        List<PlaceOrderCommand.Fee> fees = quote.offer().fees().stream()
                .map(fee -> new PlaceOrderCommand.Fee(fee.kind(), fee.sku(), fee.amount(), fee.taxRate()))
                .toList();
        OrderSummary order = quotedOrders.placeQuotedOrder(new PlaceOrderCommand(conversionRequestId(quote.id()),
                quote.customerId(), shippingAddressId, conversion.billingAddressId(), true, lines, fees,
                agreedAddress));
        Instant now = clock.instant();
        quote.convert(order.orderId(), now);
        quotes.save(quote);
        transition(quote,quote.revision(), QuoteStatus.ACCEPTED, QuoteStatus.CONVERTED,
                order.orderNumber(), null, now, user.userId());
        log.info("Quote {} converted into order {} ({})", quote.quoteNumber(), order.orderNumber(), order.status());
        return view(quote);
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
            throw new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION, "Quote %s is being revised".formatted(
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
     * The customer's own price for one of its SKUs (13 BR-05: tiers by cartons, a price per piece), if it has one: what
     * a line starts from and is measured against first.
     */
    private Optional<PriceSchedule> ownPrice(UUID customerId, String sku) {
        return catalog.customerPrice(customerId, sku);
    }

    /**
     * The standard price behind one of the customer's SKUs - its variant's (13 BR-04 as changed on 2026-11-26) - if it
     * has one: what a line starts from and is measured against when the customer has no price of its own there.
     */
    private Optional<PriceSchedule> standardPrice(String sku) {
        return Optional.ofNullable(customerSkus.sourceSkusOf(List.of(sku)).get(sku)).flatMap(catalog::standardPrice);
    }

    /**
     * 14 BR-10: every price break of the offer against its reference - the customer's own price, else the standard
     * price behind the SKU - at the configured threshold. One read of the customer's SKUs for the whole offer.
     */
    private QuotePriceCheck.Result priceCheck(UUID customerId, Quote.Offer offer) {
        List<String> skus = offer.lines().stream().filter(line -> !line.legacy()).map(line -> line.sku().code())
                .distinct().toList();
        Map<String, String> sources = skus.isEmpty() ? Map.of() : customerSkus.sourceSkusOf(skus);
        Map<String, QuotePriceCheck.Reference> own = new java.util.HashMap<>();
        Map<String, QuotePriceCheck.Reference> standard = new java.util.HashMap<>();
        for (String sku : skus) {
            ownPrice(customerId, sku).ifPresent(schedule ->
                    own.put(sku, reference(QuotePriceCheck.Source.CUSTOMER_PRICE, schedule)));
            String source = sources.get(sku);
            if (source != null) {
                catalog.standardPrice(source).ifPresent(schedule ->
                        standard.put(sku, reference(QuotePriceCheck.Source.STANDARD_PRICE, schedule)));
            }
        }
        return QuotePriceCheck.of(offer.lines(), own, standard, priceApprovalPercent);
    }

    private static QuotePriceCheck.Reference reference(QuotePriceCheck.Source source, PriceSchedule schedule) {
        return new QuotePriceCheck.Reference(source, schedule.tiers().stream()
                .map(tier -> new QuotePriceCheck.Break(tier.minQuantity(), tier.unitPrice().amount())).toList());
    }

    private static List<PriceCheckLine> checkLines(QuotePriceCheck.Result check) {
        return check.lines().stream().map(line -> new PriceCheckLine(line.lineNo(), line.sku(), line.cartons(),
                line.needsApproval(), line.tiers().stream().map(tier -> new PriceCheckTier(tier.minQuantity(),
                        tier.unitPrice(), tier.referencePrice(), tier.source() == null ? null : tier.source().name(),
                        tier.discountPercent(), tier.needsApproval())).toList())).toList();
    }

    /** The breaks measured, kept on the review as decided on. */
    private String linesJson(QuotePriceCheck.Result check) {
        try {
            return json.writeValueAsString(checkLines(check));
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException("Could not record the price check", impossible);
        }
    }

    private List<PriceCheckLine> readLines(String document) {
        try {
            return json.readValue(document, new com.fasterxml.jackson.core.type.TypeReference<List<PriceCheckLine>>() {
            });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable price review lines", e);
        }
    }

    /**
     * Builds and verifies the offer: every line is cartons of one of this customer's own SKUs, written in the SKU's
     * carton unit at its factor now (14 BR-08), its omitted tiers filled from the customer's own price. An edit replaces
     * the lines (new ids); nothing was accepted on a draft.
     */
    private Quote.Offer offer(UUID customerId, Draft draft) {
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
        Map<String, UomConversion> cartonUnits = cartonUnits(skus);
        Map<String, Integer> cartonsBySku = new java.util.HashMap<>();
        draft.lines().forEach(line -> cartonsBySku.merge(new Sku(line.sku()).code(), line.cartons(), Integer::sum));
        // 14 BR-21: each line's VAT follows its product's tax class, copied with the price; a product without one
        // leaves the line without a rate, and the quote is not sent until it has one. The rate is the one in force on
        // the day the offer is drawn up (HĐ-7: a VAT reduction such as NĐ 174/2025's 8% through 2026), not the class's
        // own: a contract of 2026 then says 8%, and its 2026 invoices - which take the rate of the day of delivery -
        // agree with it. Goods of that contract delivered after the reduction ends are invoiced at the rate of their
        // day and flagged (TAX_RATE_DIFFERS_FROM_CONTRACT) for the accountant: the law's rate wins over the contract's.
        Map<String, com.stockflow.product.api.TaxClass> classes = products.taxClassesOf(skus);
        Map<String, BigDecimal> rates = taxRates.onDay(today());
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
                    : line.unpricedWithoutOwnPrice() ? ownTiersOrNone(customerId, sku, cartonsBySku.get(sku.code()))
                    : defaultTiers(customerId, sku, cartonsBySku.get(sku.code()));
            String taxClass = classes.containsKey(sku.code()) ? classes.get(sku.code()).name() : null;
            List<Integer> split = line.batchCartons() != null ? line.batchCartons() : !batchesValid ? null
                    : com.stockflow.order.internal.domain.DeliveryBatchSplit.even(line.cartons(), batches);
            lines.add(QuoteLine.carton(Identifiers.newId(), lineNo++, sku, carton.id(), carton.factor(), line.cartons(),
                    tiers, null, null, taxClass, taxClass == null ? null : rates.get(taxClass), split,
                    line.shippingSurchargePerCarton(), null));
        }
        BigDecimal derived = surcharged ? com.stockflow.order.internal.domain.FreightBudgetMath.fee(lines.stream()
                .map(l -> new com.stockflow.order.internal.domain.FreightBudgetMath.Surcharge(l.quantity(),
                        l.shippingSurchargePerCarton())).toList()) : null;
        List<com.stockflow.order.internal.domain.QuoteFee> fees = fees(draft.fees(), lines, classes, rates, derived);
        // VC-7: the address, snapshotted now from the customer's book; the province is the address's.
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address = draft.deliveryAddressId() == null ? null
                : QuoteShippingBudgetService.deliveryAddress(customers, customerId, draft.deliveryAddressId());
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
        // VC-9: a warehouse in use, for the route only.
        if (draft.originWarehouseId() != null) {
            requireActiveWarehouse(draft.originWarehouseId());
        }
        if (draft.requestedDeliveryDate() != null && draft.requestedDeliveryDate().isBefore(today())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "The requested delivery date cannot be in the past").localized("refusal.quote.requestedDatePast");
        }
        return new Quote.Offer(draft.validUntil().truncatedTo(java.time.temporal.ChronoUnit.MICROS), draft.terms(),
                draft.requestedDeliveryDate(), lines, fees, batches, provinceCode, provinceName, address,
                draft.originWarehouseId());
    }

    /**
     * VC-9: the origin warehouse exists and is in use.
     *
     * @throws BusinessException 404 {@code WAREHOUSE_NOT_FOUND}; 409 {@code QUOTE_ORIGIN_WAREHOUSE_INACTIVE}
     */
    private com.stockflow.warehouse.api.WarehouseView requireActiveWarehouse(UUID warehouseId) {
        com.stockflow.warehouse.api.WarehouseView warehouse = warehouses.findWarehouse(warehouseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        if (!warehouse.active()) {
            throw new BusinessException(ErrorCode.QUOTE_ORIGIN_WAREHOUSE_INACTIVE,
                    "Warehouse " + warehouse.name() + " is no longer active")
                    .localized("refusal.quote.originWarehouseInactive", warehouse.name());
        }
        return warehouse;
    }

    /**
     * What a quote's shipping must be to go to the customer (HOP-DONG-API §3.3 Q5), in this order after the offer's own
     * checks: the delivery address (VC-7) and the origin warehouse (VC-9), the warehouse still in use, every line's
     * surcharge (VC-2), and a budget estimated for exactly this offer (VC-14, §1.8). Read-only: a refusal changes
     * nothing. The aggregate and {@code tg_quote_send_ready} state the first part again at the transition.
     */
    private void requireFreightReady(Quote quote, Instant now) {
        quote.requireOfferReady(now);
        quote.requireDeliveryPlan();
        requireActiveWarehouse(quote.offer().originWarehouseId());
        quote.requireSurcharges();
        shippingSnapshots.requireBudgetMatches(quote.id(), quote.quoteNumber(), quote.offer().plannedDeliveryBatches(),
                sentFreight(quote.offer()));
    }

    /** The offer's shipping as the v3 fingerprint and the SENT snapshot read it. */
    private static QuoteShippingSnapshots.SentFreight sentFreight(Quote.Offer offer) {
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address = offer.deliveryAddress();
        BigDecimal fee = offer.fees().stream().filter(f -> f.kind() == com.stockflow.order.api.FeeKind.SHIPPING_FEE
                && f.amount() != null).map(f -> f.amount().amount()).findFirst().orElse(BigDecimal.ZERO);
        return new QuoteShippingSnapshots.SentFreight(offer.originWarehouseId(), QuoteShippingEstimateService
                .addressKey(address, offer.deliveryProvinceCode()),
                offer.lines().stream().filter(line -> !line.legacy())
                        .map(line -> new QuoteShippingSnapshots.SentLine(line.sku().code(), line.quantity(),
                                line.batchCartons(), line.shippingSurchargePerCarton())).toList(), fee);
    }

    /** The v3 fingerprint of the offer: what a budget estimate must have been made for to be sent with it. */
    private static String offerFingerprint(Quote.Offer offer) {
        QuoteShippingSnapshots.SentFreight freight = sentFreight(offer);
        return QuoteShippingEstimateService.budgetFingerprint(freight.originWarehouseId(), freight.deliveryAddressKey(),
                offer.plannedDeliveryBatches() == null ? 0 : offer.plannedDeliveryBatches(), freight.lines());
    }

    /**
     * A SKU still produced for the first time when the quote is sent has its plate fee (14 BR-17): the draft got one when
     * it was last edited, but an order of the SKU may have been cancelled since, or the draft may predate fee lines.
     * Sales edits the draft, which adds it, and prices or waives it. The other way round, the plate is charged once
     * (QD4): a SKU produced since the draft was edited - confirmed on an order, or in production - is refused with its
     * plate fee still on; Sales edits the draft and takes the fee off (an edit that keeps it is refused as well).
     */
    private void requirePlateFees(Quote quote) {
        if (quote.offer().legacy()) {
            return;
        }
        List<String> skus = quote.offer().lines().stream().map(line -> line.sku().code()).distinct().toList();
        java.util.Set<String> produced = production.producedBefore(skus);
        java.util.Set<String> withFee = quote.offer().fees().stream()
                .filter(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE)
                .map(fee -> fee.sku().code()).collect(java.util.stream.Collectors.toSet());
        List<String> missing = skus.stream().filter(sku -> !produced.contains(sku) && !withFee.contains(sku)).sorted()
                .toList();
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_MISSING, ("Quote %s: %s produced for the first time "
                    + "without a plate fee; edit the quote to add it").formatted(quote.quoteNumber(), missing))
                    .localized("refusal.quote.plateFeeMissing", quote.quoteNumber(), String.join(", ", missing));
        }
        List<String> charged = withFee.stream().filter(produced::contains).sorted().toList();
        if (!charged.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, ("Quote %s: %s produced before still "
                    + "carries a plate fee; edit the quote to drop it").formatted(quote.quoteNumber(), charged))
                    .localized("refusal.quote.plateFeeProduced", quote.quoteNumber(), String.join(", ", charged));
        }
    }

    /**
     * The fee lines of a draft (14 BR-17, BR-20): a plate fee for each SKU on it produced for the first time - added by
     * the system, priced by Sales (its amount from the draft when Sales gave one) - and the shipping fee, at most one:
     * the sum of the lines' surcharges ({@code derivedShipping}, VC-1) once a line carries one, else the one Sales typed
     * (a draft of the old form, O-13). A plate fee for a SKU produced before, or not on the quote, is refused rather
     * than dropped.
     */
    private List<com.stockflow.order.internal.domain.QuoteFee> fees(List<Fee> given, List<QuoteLine> lines,
                                                                     Map<String, com.stockflow.product.api.TaxClass> classes,
                                                                     Map<String, BigDecimal> rates,
                                                                     BigDecimal derivedShipping) {
        List<String> skus = lines.stream().map(line -> line.sku().code()).distinct().toList();
        java.util.Set<String> produced = production.producedBefore(skus);
        Map<String, com.stockflow.common.domain.Money> plates = new LinkedHashMap<>();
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
            } else if (produced.contains(sku)) {
                errors.add(FieldError.localized(field + ".sku", "%s was produced before: a reorder has no plate fee "
                        .formatted(sku) + "(14 BR-17)", "PLATE_FEE", "refusal.quote.plateFeeReorder", sku));
            } else if (plates.containsKey(sku)) {
                errors.add(FieldError.localized(field + ".sku", "one plate fee per SKU", "PLATE_FEE",
                        "refusal.quote.onePlateFee", sku));
            } else {
                plates.put(sku, fee.amount() == null ? null : feeAmount(field, fee.amount(), errors));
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
            if (!produced.contains(sku)) {
                String taxClass = classes.containsKey(sku) ? classes.get(sku).name() : null;
                fees.add(new com.stockflow.order.internal.domain.QuoteFee(Identifiers.newId(),
                        com.stockflow.order.api.FeeKind.PLATE_FEE, new Sku(sku), plates.get(sku), taxClass,
                        taxClass == null ? null : rates.get(taxClass)));
            }
        }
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
     * kltn-docs 14 step 2: a line's price starts from the customer's own price for the SKU (13 BR-05), else from the
     * standard price of its variant (13 BR-04 as changed on 2026-11-26), read at the draft's cartons of it. Copied into
     * the quote, so a later price change does not move a quote while it is valid (14 BR-06). Sales may enter any valid
     * tiers instead; a quote priced too far below its reference waits for the Sales Manager when it is sent (14 BR-10).
     *
     * <p>The customer's own price when it has one, whatever the cartons - the standard price only for a SKU without one.
     * Neither price, or the cartons below where the one that applies starts: Sales negotiates and enters the line's tiers
     * - a first tier's price is never applied to fewer cartons, and the refusal says so instead of reading as a quote MOQ
     * the customer never saw (user decision P4).</p>
     */
    private Optional<PriceSchedule> startingPrice(UUID customerId, Sku sku, int cartons) {
        // The customer's own price when it has one - never the standard price behind it, which would offer the customer
        // another list than the one negotiated; the standard price only for a SKU without one (13 BR-05).
        Optional<PriceSchedule> own = ownPrice(customerId, sku.code());
        return (own.isPresent() ? own : standardPrice(sku.code())).filter(schedule -> cartons >= schedule.moq());
    }

    /** The tiers a line starts from when they apply at {@code cartons}; none - a line for Sales to price - otherwise. */
    private List<PriceTier> ownTiersOrNone(UUID customerId, Sku sku, int cartons) {
        return startingPrice(customerId, sku, cartons)
                .map(schedule -> schedule.tiers().stream()
                        .map(t -> PriceTier.of(t.minQuantity(), t.unitPrice().amount())).toList())
                .orElse(List.of());
    }

    private List<PriceTier> defaultTiers(UUID customerId, Sku sku, int cartons) {
        Optional<PriceSchedule> starting = startingPrice(customerId, sku, cartons);
        if (starting.isEmpty()) {
            Optional<PriceSchedule> any = ownPrice(customerId, sku.code()).or(() -> standardPrice(sku.code()));
            // Below where that price starts: Sales enters the agreed tiers.
            if (any.isEmpty()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Neither the customer's own price nor a "
                        + "standard price is set for " + sku.code() + "; enter the line's price tiers")
                        .localized("refusal.quote.noOwnPrice", sku.code());
            }
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "%d cartons of %s is below the price minimum of %d cartons; enter the negotiated price "
                            .formatted(cartons, sku.code(), any.get().moq()) + "tiers")
                    .localized("refusal.quote.belowOwnPriceMinimum", cartons, sku.code(), any.get().moq());
        }
        return starting.get().tiers().stream()
                .map(t -> PriceTier.of(t.minQuantity(), t.unitPrice().amount())).toList();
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

    /** Derived from the quote, so every conversion attempt of one quote names the same order request. */
    static UUID conversionRequestId(UUID quoteId) {
        return UUID.nameUUIDFromBytes(("quote-conversion:" + quoteId).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * VC-14, HOP-DONG-API §1.8: the budget of the revision just sent, kept in the transaction that sent it - as
     * {@code sentBy} sent it, who follows it with the customer - and each line's budget per carton written on the line,
     * which the order copies at conversion (VC-11). Refuses the send ({@code QUOTE_SHIPPING_ESTIMATE_STALE}) when no
     * budget was estimated for exactly this offer: the lines, batches, address and warehouse.
     */
    private void recordShippingSnapshot(Quote quote) {
        QuoteShippingSnapshots.SentFreight freight = sentFreight(quote.offer());
        Map<String, BigDecimal> perCarton = shippingSnapshots.recordAtSend(quote.id(), quote.revision(),
                quote.offer().plannedDeliveryBatches(), freight.lines(), quote.sentBy(), quote.sentAt(), freight);
        Map<UUID, BigDecimal> byLine = new java.util.HashMap<>();
        quote.offer().lines().forEach(line -> {
            BigDecimal budget = perCarton.get(line.sku().code());
            if (budget != null) {
                byLine.put(line.id(), budget);
            }
        });
        quote.recordFreightBudgets(byLine);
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
        // VC-2, VC-4: the newest budget estimate beside the fee - staff only.
        Optional<QuoteShippingSnapshots.LatestBudget> budget = forCustomer ? Optional.empty()
                : shippingSnapshots.latestBudget(quote.id());
        List<UUID> actors = forCustomer ? List.of() : java.util.stream.Stream.concat(
                        rows.stream().map(QuoteSearch.Transition::changedBy),
                        java.util.stream.Stream.of(quote.sentBy(), quote.respondedBy(),
                                review.map(QuotePriceReviews.Review::submittedBy).orElse(null),
                                review.map(QuotePriceReviews.Review::decidedBy).orElse(null),
                                budget.map(QuoteShippingSnapshots.LatestBudget::computedBy).orElse(null)))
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
            Optional<QuoteSearch.Transition> asked = rows.stream()
                    .filter(t -> t.toStatus() == QuoteStatus.CHANGES_REQUESTED).reduce((first, last) -> last);
            shownStatus = QuoteStatus.CHANGES_REQUESTED;
            shownFeedback = asked.map(QuoteSearch.Transition::reason).orElse(null);
            shownRespondedAt = asked.map(QuoteSearch.Transition::changedAt).orElse(null);
            shownRespondedBy = asked.map(QuoteSearch.Transition::changedBy).orElse(null);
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
                    // VC-2, VC-10, VC-11: how Sales ship the line is internal - the customer sees one fee line.
                    forCustomer ? null : line.batchCartons(), forCustomer ? null : line.shippingSurchargePerCarton(),
                    forCustomer ? null : line.freightBudgetPerCarton()));
        }
        List<FeeView> fees = new ArrayList<>();
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            fees.add(new FeeView(fee.id(), fee.kind(), fee.sku() == null ? null : fee.sku().code(), amount(fee.amount()),
                    fee.taxClass(), fee.taxRate(), amount(fee.tax())));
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
        PriceReviewView priceReview = review.map(r -> new PriceReviewView(r.id(), r.revision(), r.outcome().name(),
                r.thresholdPercent(), r.submittedAt(), r.submittedBy(), names.get(r.submittedBy()), r.decidedAt(),
                r.decidedBy(), r.decidedBy() == null ? null : names.get(r.decidedBy()), r.reason(),
                readLines(r.lines()))).orElse(null);
        // 14 BR-10: what sending the draft would decide, as its prices stand now - for Sales editing it.
        PriceCheckView priceCheck = null;
        if (!forCustomer && quote.status() == QuoteStatus.DRAFT && !offer.legacy()) {
            QuotePriceCheck.Result check = priceCheck(quote.customerId(), offer);
            priceCheck = new PriceCheckView(check.thresholdPercent(), check.needsApproval(), checkLines(check));
        }
        UUID originWarehouseId = forCustomer ? null : offer.originWarehouseId();
        String originWarehouseName = originWarehouseId == null ? null : warehouses.findWarehouse(originWarehouseId)
                .map(com.stockflow.warehouse.api.WarehouseView::name).orElse(null);
        FreightView freight = budget.map(b -> freightView(b, offer, names)).orElse(null);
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
                addressView(offer.deliveryAddress()), originWarehouseId, originWarehouseName,
                !forCustomer && offer.shippingFeeDerived(), freight);
    }

    /** VC-2: the budget beside the fee of the offer as it stands - the difference shown, never refused. */
    private static FreightView freightView(QuoteShippingSnapshots.LatestBudget budget, Quote.Offer offer,
                                           Map<UUID, String> names) {
        BigDecimal fee = sentFreight(offer).shippingFee();
        return new FreightView(budget.estimateId(), budget.fingerprint().equals(offerFingerprint(offer)),
                budget.status(), budget.notPricedReason(), budget.routeKind(), budget.contingencyPercent(),
                budget.estimatedCost(), budget.budget(), budget.suggestedFee(), fee,
                com.stockflow.order.internal.domain.FreightBudgetMath.difference(fee, budget.budget()),
                com.stockflow.order.internal.domain.FreightBudgetMath.differencePercent(fee, budget.budget()),
                budget.computedAt(), names.get(budget.computedBy()));
    }

    /** The offer a reader is shown of a quote, at which revision, and whether it is a revision being written. */
    private record Shown(Quote.Offer offer, int revision, boolean revising) {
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
                        : QuoteLine.legacy(id, lineNo, new Sku(line.path("blankSku").asText()),
                                UUID.fromString(line.path("designSnapshotId").asText()),
                                textOrNull(line.path("printSpec")), line.path("quantity").asInt(), tiers, null, null));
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
