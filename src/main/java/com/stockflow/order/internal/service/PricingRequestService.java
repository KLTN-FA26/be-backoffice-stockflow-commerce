package com.stockflow.order.internal.service;

import com.stockflow.catalog.api.CatalogService;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.PricingRequestCancelled;
import com.stockflow.contracts.PricingRequestCreated;
import com.stockflow.contracts.PricingRequestReturned;
import com.stockflow.contracts.PricingRequestStepDueSoon;
import com.stockflow.contracts.PricingRequestStepOverdue;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.customer.api.ListCustomersQuery;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.DeliveryBatchSplit;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingDeliveryAddress;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.SupplementRules;
import com.stockflow.order.internal.repository.PricingRequestJpaRepository;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sales' side of a pricing request (quote rework 18/12, QUYET-DINH step 2; HOP-DONG-API §2): the form's prefill, the
 * confirmation that forwards it to the coordinator (AWAITING_ROUTE), a revision sent again, a cancellation, the return
 * to Sales from either step, and the queues every role reads. The coordinator's feasibility confirmation and the
 * Accountant's costing are {@link PricingFeasibilityService} and {@link PricingCostService}.
 *
 * <p><b>Lock order</b> (THIET-KE-BE §3). Confirming: {@code pricing-request-create:<client key>} first, then - from a
 * design request - the design request under its project's lock ({@link QuoteRequests#lockProjectRequest}) and
 * {@code pricing-request-source:<design request>}; the request is inserted and the design request closed in the same
 * transaction. Every other write: the request {@code FOR UPDATE} first ({@link PricingRequestRepository#findForUpdate});
 * a cancellation of a request confirmed from a design request then opens that design request again under its
 * project's lock (decision of 19/12/2026) - confirming takes no pricing request's row lock, so the two never cross.
 * Events are published inside the transaction and delivered after commit.</p>
 *
 * <p><b>Who.</b> A Sales Staff acts only for the customers they act for (14 BR-25): another customer's request reads as
 * missing (404 {@code PRICING_REQUEST_NOT_FOUND}); a step on a customer owned by someone else is the usual 409
 * {@code CUSTOMER_OWNED_BY_OTHER_SALES}.</p>
 */
@Service
public class PricingRequestService {

    private static final Logger log = LoggerFactory.getLogger(PricingRequestService.class);

    /** A line Sales confirm. */
    public record LineInput(String sku, UUID designId, int cartons, List<Integer> batchCartons, UUID amendsOrderLineId) {
    }

    /** What Sales confirm (HOP-DONG-API §2.5). */
    public record Create(UUID requestId, PricingRequestSource source, UUID customerId, UUID sourceQuoteRequestId,
                         UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId, int batchCount,
                         LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates, UUID deliveryAddressId,
                         String salesNote, List<LineInput> lines, String belowMoqNote) {

        /** A confirmation with no note about a line below its MOQ. */
        public Create(UUID requestId, PricingRequestSource source, UUID customerId, UUID sourceQuoteRequestId,
                      UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId, int batchCount,
                      LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates, UUID deliveryAddressId,
                      String salesNote, List<LineInput> lines) {
            this(requestId, source, customerId, sourceQuoteRequestId, requotedFromQuoteId, requotedFromOrderId,
                    amendsOrderId, batchCount, requestedDeliveryDate, deliveryDates, deliveryAddressId, salesNote,
                    lines, null);
        }
    }

    /** A revision Sales send again (HOP-DONG-API §2.6): the source stays the request's. */
    public record Revise(long version, String revisionReason, int batchCount, LocalDate requestedDeliveryDate,
                         List<LocalDate> deliveryDates, UUID deliveryAddressId, String salesNote,
                         List<LineInput> lines, String belowMoqNote) {

        /** A revision with no note about a line below its MOQ. */
        public Revise(long version, String revisionReason, int batchCount, LocalDate requestedDeliveryDate,
                      List<LocalDate> deliveryDates, UUID deliveryAddressId, String salesNote,
                      List<LineInput> lines) {
            this(version, revisionReason, batchCount, requestedDeliveryDate, deliveryDates, deliveryAddressId,
                    salesNote, lines, null);
        }
    }

    /** The request confirmed, and whether this call created it (201) or found it (200). */
    public record Confirmed(PricingRequestViews.Detail request, boolean created) {
    }

    /** A queue's filters (HOP-DONG-API §2.1). */
    public record Criteria(List<PricingRequestStatus> statuses, PricingRequest.Step step, Boolean overdue,
                           UUID customerId, boolean responsibleToMe, String q, int page, int size, String sort) {
    }

    /** What a prefill reads from (HOP-DONG-API §2.4): exactly one source. */
    public record PrefillSource(UUID quoteRequestId, UUID fromQuoteId, UUID fromOrderId, UUID customerId,
                                List<String> skus, UUID amendsOrderId) {
    }

    /** How many reminders the job sent. */
    public record Notices(int dueSoon, int overdue) {
    }

    private final PricingRequestRepository requests;
    private final PricingRequestJpaRepository locks;
    private final PricingRequestQueries queries;
    private final PricingRequestReads reads;
    private final CustomerService customers;
    private final CustomerOwnership ownership;
    private final SalesReach reach;
    private final QuoteRequests quoteRequests;
    private final SkuDesigns skuDesigns;
    private final CustomerSkus customerSkus;
    private final UomConversionService units;
    private final DeliveryAddressSnapshots addresses;
    private final MarginPolicyReader policies;
    private final QuoteRepository quotes;
    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final ApplicationEventPublisher events;
    private final CatalogService catalog;
    private final Clock clock;

    PricingRequestService(PricingRequestRepository requests, PricingRequestJpaRepository locks,
                          PricingRequestQueries queries, PricingRequestReads reads, CustomerService customers,
                          CustomerOwnership ownership, SalesReach reach, QuoteRequests quoteRequests,
                          SkuDesigns skuDesigns, CustomerSkus customerSkus, UomConversionService units,
                          DeliveryAddressSnapshots addresses, MarginPolicyReader policies, QuoteRepository quotes,
                          OrderRepository orders, SalesContractRepository contracts,
                          ApplicationEventPublisher events, CatalogService catalog, Clock clock) {
        this.requests = requests;
        this.locks = locks;
        this.queries = queries;
        this.reads = reads;
        this.customers = customers;
        this.ownership = ownership;
        this.reach = reach;
        this.quoteRequests = quoteRequests;
        this.skuDesigns = skuDesigns;
        this.customerSkus = customerSkus;
        this.units = units;
        this.addresses = addresses;
        this.policies = policies;
        this.quotes = quotes;
        this.orders = orders;
        this.contracts = contracts;
        this.events = events;
        this.catalog = catalog;
        this.clock = clock;
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<PricingRequestViews.Row> list(CurrentUser user, Criteria criteria) {
        String orderBy = orderBy(criteria.sort());
        Pages.of(criteria.page(), criteria.size());
        PricingRequestQueries.IdPage page = queries.search(queryCriteria(user, criteria), orderBy, criteria.page(),
                criteria.size());
        List<PricingRequestViews.Row> rows = reads.rows(requests.findAllById(page.ids()));
        int totalPages = criteria.size() == 0 ? 0 : (int) ((page.total() + criteria.size() - 1) / criteria.size());
        return new PageResponse<>(rows, criteria.page(), criteria.size(), page.total(), totalPages,
                criteria.page() + 1 < totalPages, criteria.page() > 0);
    }

    @Transactional(readOnly = true)
    public Map<String, Long> statusCounts(CurrentUser user, Criteria criteria) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (PricingRequestStatus status : List.of(PricingRequestStatus.AWAITING_ROUTE,
                PricingRequestStatus.AWAITING_COST, PricingRequestStatus.COSTED, PricingRequestStatus.QUOTED,
                PricingRequestStatus.RETURNED)) {
            counts.put(status.name(), 0L);
        }
        counts.put("overdue", 0L);
        Map<String, Long> found = queries.statusCounts(queryCriteria(user, new Criteria(null, null, null,
                criteria.customerId(), criteria.responsibleToMe(), null, 0, 1, null)));
        found.forEach((status, n) -> {
            if (counts.containsKey(status)) {
                counts.put(status, n);
            }
        });
        return counts;
    }

    @Transactional(readOnly = true)
    public PricingRequestViews.Detail get(CurrentUser user, UUID id) {
        return reads.detail(user, readable(user, id));
    }

    /** The request {@code id} if the caller may read it; else 404, as a request of another customer. */
    PricingRequest readable(CurrentUser user, UUID id) {
        PricingRequest request = requests.findById(id).orElseThrow(PricingRequestService::notFound);
        if (!reads.mayRead(user, request.customerId())) {
            throw notFound();
        }
        return request;
    }

    private PricingRequestQueries.Criteria queryCriteria(CurrentUser user, Criteria c) {
        Set<UUID> visible = reads.visibleCustomers(user);
        if (c.responsibleToMe()) {
            Set<UUID> mine = reach.reachOf(user.userId(), null).responsible();
            visible = visible == null ? mine : intersect(visible, mine);
        }
        Set<String> statuses = new LinkedHashSet<>();
        if (c.statuses() != null) {
            c.statuses().forEach(s -> statuses.add(s.name()));
        }
        if (c.step() != null) {
            statuses.add(c.step() == PricingRequest.Step.ROUTING ? PricingRequestStatus.AWAITING_ROUTE.name()
                    : PricingRequestStatus.AWAITING_COST.name());
        }
        Set<UUID> byName = null;
        if (c.q() != null && !c.q().isBlank()) {
            byName = new LinkedHashSet<>();
            for (CustomerSummary found : customers.list(new ListCustomersQuery(0, Pages.MAX_PAGE_SIZE, c.q().strip(),
                    null, null, null, null, null, null)).items()) {
                byName.add(found.customerId());
            }
        }
        return new PricingRequestQueries.Criteria(statuses, c.overdue(), c.customerId(), visible, c.q(), byName,
                clock.instant());
    }

    private static Set<UUID> intersect(Set<UUID> a, Set<UUID> b) {
        Set<UUID> both = new LinkedHashSet<>(a);
        both.retainAll(b);
        return both;
    }

    private static String orderBy(String sort) {
        if (sort == null || sort.isBlank()) {
            return null;
        }
        String[] parts = sort.split(",");
        String column = PricingRequestQueries.SORTS.get(parts[0].strip());
        String direction = parts.length > 1 ? parts[1].strip().toLowerCase(java.util.Locale.ROOT) : "asc";
        if (column == null || !(direction.equals("asc") || direction.equals("desc"))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "sort is one of "
                    + PricingRequestQueries.SORTS.keySet() + ", asc or desc",
                    List.of(FieldError.of("sort", "not a sort of this list")));
        }
        return column.replace(", ", " " + direction + ", ") + " " + direction + " NULLS LAST";
    }

    // ---- prefill (§2.4) ---------------------------------------------------------------------------------------------

    /**
     * What the confirm form starts with: read, nothing written. The customer's batch count, else the count of their
     * dates, else 1; each line split evenly over the batches ({@link DeliveryBatchSplit#even}) as a suggestion.
     *
     * @throws BusinessException 400 for not exactly one source; 404 {@code NOT_FOUND}; 422
     *         {@code PRICING_REQUEST_SOURCE_INVALID} ({@code details.reason})
     */
    @Transactional(readOnly = true)
    public PricingRequestViews.Draft prefill(CurrentUser user, PrefillSource source) {
        long given = java.util.stream.Stream.of(source.quoteRequestId(), source.fromQuoteId(), source.fromOrderId(),
                source.customerId(), source.amendsOrderId()).filter(Objects::nonNull).count();
        if (given != 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name exactly one source of the request",
                    List.of(FieldError.of("quoteRequestId", "exactly one of quoteRequestId, fromQuoteId, fromOrderId, "
                            + "customerId, amendsOrderId")));
        }
        List<String> warnings = new ArrayList<>();
        if (source.quoteRequestId() != null) {
            QuoteRequests.ProjectRequest asked = quoteRequests.projectRequest(source.quoteRequestId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            requireReachable(user, asked.customerId());
            requireOpenAndApproved(asked);
            int batches = batchCountOf(asked);
            List<DraftSeed> seeds = asked.lines().stream().map(l -> new DraftSeed(l.customerSku(), l.designId(),
                    l.designName(), l.cartons(), null)).toList();
            UUID address = asked.deliveryAddressId();
            return draft(PricingRequestSource.QUOTE_REQUEST, asked.customerId(), asked.projectId(),
                    source.quoteRequestId(), null, null, null, batches, asked.desiredDeliveryDate(),
                    asked.desiredDeliveryDates(), address, seeds, warnings);
        }
        if (source.fromQuoteId() != null) {
            Quote quote = quotes.findById(source.fromQuoteId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            requireReachable(user, quote.customerId());
            List<DraftSeed> seeds = quote.offer().lines().stream()
                    .map(l -> new DraftSeed(l.sku().code(), null, null, l.quantity(), null)).toList();
            UUID address = quote.offer().deliveryAddress() == null ? null : quote.offer().deliveryAddress().addressId();
            return draft(PricingRequestSource.REQUOTE, quote.customerId(), quote.projectId(), null, quote.id(), null,
                    null, 1, null, List.of(), address, seeds, warnings);
        }
        if (source.fromOrderId() != null) {
            Order order = orders.findById(new OrderId(source.fromOrderId()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            requireReachable(user, order.customerId());
            List<DraftSeed> seeds = order.lines().stream().filter(l -> l.cartons() != null)
                    .map(l -> new DraftSeed(l.sku().code(), null, null, l.cartons(), null)).toList();
            return draft(PricingRequestSource.REQUOTE, order.customerId(), null, null, null, order.id().value(), null,
                    1, null, List.of(), null, seeds, warnings);
        }
        if (source.amendsOrderId() != null) {
            Order order = amendable(user, source.amendsOrderId());
            List<DraftSeed> seeds = order.lines().stream().filter(l -> l.cartons() != null)
                    .map(l -> new DraftSeed(l.sku().code(), null, null, l.cartons(), l.id())).toList();
            return draft(PricingRequestSource.SUPPLEMENT, order.customerId(), null, null, null, null,
                    order.id().value(), 1, null, List.of(), null, seeds, warnings);
        }
        CustomerSummary customer = customers.findById(source.customerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        requireReachable(user, customer.customerId());
        List<String> skus = source.skus() == null ? List.of() : source.skus().stream().distinct().toList();
        Set<String> owned = skus.isEmpty() ? Set.of() : customerSkus.activeOwnedBy(customer.customerId(), skus);
        List<DraftSeed> seeds = skus.stream().filter(owned::contains)
                .map(sku -> new DraftSeed(sku, null, null, 1, null)).toList();
        return draft(PricingRequestSource.REORDER, customer.customerId(), null, null, null, null, null, 1, null,
                List.of(), null, seeds, warnings);
    }

    private record DraftSeed(String sku, UUID designId, String designName, int cartons, UUID amendsOrderLineId) {
    }

    private PricingRequestViews.Draft draft(PricingRequestSource source, UUID customerId, UUID projectId,
                                            UUID quoteRequestId, UUID fromQuoteId, UUID fromOrderId,
                                            UUID amendsOrderId, int batches, LocalDate wanted,
                                            List<LocalDate> wantedDates, UUID addressId, List<DraftSeed> seeds,
                                            List<String> warnings) {
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<LocalDate> dates = wantedDates.stream().filter(d -> !d.isBefore(today)).toList();
        LocalDate requested = wanted != null && !wanted.isBefore(today) ? wanted
                : dates.isEmpty() ? null : dates.getFirst();
        if (!dates.isEmpty() && !dates.getFirst().equals(requested)) {
            dates = List.of();
        }
        UUID address = addressId != null ? addressId : addresses.defaultShipping(customerId).orElse(null);
        if (address == null) {
            warnings.add("ADDRESS_MISSING");
        }
        List<String> skus = seeds.stream().map(DraftSeed::sku).filter(Objects::nonNull).distinct().toList();
        Map<String, SkuDesign> designs = skus.isEmpty() ? Map.of() : skuDesigns.ofSkus(skus);
        Map<String, CustomerSku> found = skus.isEmpty() ? Map.of() : customerSkus.findAll(skus);
        Map<String, UomConversion> cartons = cartonsOf(skus);
        Map<String, Integer> moqs = moqsOf(found);
        List<PricingRequestViews.DraftLine> lines = new ArrayList<>();
        for (DraftSeed seed : seeds) {
            if (seed.sku() == null) {
                continue;
            }
            SkuDesign design = designs.get(seed.sku());
            CustomerSku sku = found.get(seed.sku());
            UomConversion carton = cartons.get(seed.sku());
            int count = Math.max(seed.cartons(), 1);
            lines.add(new PricingRequestViews.DraftLine(seed.sku(),
                    seed.designId() != null ? seed.designId() : design == null ? null : design.designId(),
                    seed.designName() != null ? seed.designName() : design == null ? null : design.name(),
                    sku == null ? null : sku.name(), carton == null ? 0 : carton.factor(), count,
                    DeliveryBatchSplit.even(count, batches), moqs.get(seed.sku()), seed.amendsOrderLineId()));
        }
        String customerName = customers.labels(List.of(customerId)).values().stream().findFirst()
                .map(com.stockflow.customer.api.CustomerLabel::name).orElse(null);
        return new PricingRequestViews.Draft(source.name(), customerId, customerName, projectId,
                reads.projectName(projectId).orElse(null), quoteRequestId, fromQuoteId, fromOrderId, amendsOrderId,
                batches, requested, dates, address, lines, null, warnings);
    }

    /** The customer's batch count, else the count of their dates when several, else 1 (HOP-DONG-API §2.4). */
    static int batchCountOf(QuoteRequests.ProjectRequest asked) {
        if (asked.desiredBatchCount() != null) {
            return asked.desiredBatchCount();
        }
        return Math.max(1, Math.min(asked.desiredDeliveryDates().size(), DeliveryBatchSplit.MAX_BATCHES));
    }

    // ---- confirming (§2.5) ------------------------------------------------------------------------------------------

    /**
     * Sales confirm the request and forward it to the coordinator: AWAITING_ROUTE. From a design request it closes that
     * request in the same transaction (the customer no longer edits it). The same client key, or a design request already
     * confirmed, answers the request it gave.
     */
    @Transactional
    public Confirmed create(CurrentUser user, Create command) {
        Objects.requireNonNull(command.requestId(), "requestId");
        if (command.source() == null || command.source() == PricingRequestSource.MERGE) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "source is QUOTE_REQUEST, REORDER, REQUOTE or "
                    + "SUPPLEMENT", List.of(FieldError.of("source", "MERGE comes from a quote's merge")));
        }
        locks.lockKey("pricing-request-create:" + command.requestId());
        Optional<UUID> keyed = queries.requestOfKey(command.requestId());
        if (keyed.isPresent()) {
            return new Confirmed(get(user, keyed.get()), false);
        }
        CustomerSummary customer = customers.findById(command.customerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        ownership.requireMayActFor(user, customer.customerId());
        UUID projectId = null;
        QuoteRequests.ProjectRequest asked = null;
        switch (command.source()) {
            case QUOTE_REQUEST -> {
                asked = quoteRequests.lockProjectRequest(required(command.sourceQuoteRequestId(),
                        "sourceQuoteRequestId")).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
                if (!asked.customerId().equals(customer.customerId())) {
                    throw new BusinessException(ErrorCode.NOT_FOUND);
                }
                locks.lockKey("pricing-request-source:" + asked.id());
                Map<String, Object> live = queries.ofQuoteRequests(List.of(asked.id())).get(asked.id());
                if (live != null && !PricingRequestStatus.valueOf((String) live.get("status")).ended()) {
                    // The same press twice, from another tab: the request it confirmed.
                    return new Confirmed(get(user, (UUID) live.get("id")), false);
                }
                requireOpenAndApproved(asked);
                projectId = asked.projectId();
            }
            case REQUOTE -> {
                if ((command.requotedFromQuoteId() == null) == (command.requotedFromOrderId() == null)) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A requote names one quote or one order",
                            List.of(FieldError.of("requotedFromQuoteId", "one of requotedFromQuoteId, "
                                    + "requotedFromOrderId")));
                }
                if (command.requotedFromQuoteId() != null) {
                    Quote quote = quotes.findById(command.requotedFromQuoteId())
                            .filter(q -> q.customerId().equals(customer.customerId()))
                            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
                    projectId = quote.projectId();
                } else {
                    orders.findById(new OrderId(command.requotedFromOrderId()))
                            .filter(o -> o.customerId().equals(customer.customerId()))
                            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
                }
            }
            case SUPPLEMENT -> {
                Order order = amendable(user, required(command.amendsOrderId(), "amendsOrderId"));
                if (!order.customerId().equals(customer.customerId())) {
                    throw new BusinessException(ErrorCode.NOT_FOUND);
                }
                Set<UUID> orderLines = new java.util.HashSet<>(order.lines().stream().map(OrderLine::id).toList());
                for (int i = 0; i < command.lines().size(); i++) {
                    UUID amends = command.lines().get(i).amendsOrderLineId();
                    if (amends != null && !orderLines.contains(amends)) {
                        throw new BusinessException(ErrorCode.PRICING_REQUEST_LINES_INVALID, "Line " + (i + 1)
                                + " changes a line of another order", List.of(FieldError.of(
                                "lines[" + i + "].amendsOrderLineId", "not a line of order "
                                        + order.orderNumber().value())));
                    }
                }
            }
            case REORDER -> {
                // Nothing to read: the customer's own SKUs, as any request.
            }
            default -> throw new IllegalStateException("unreachable");
        }
        requireActive(customer);
        if (projectId == null && (command.source() == PricingRequestSource.REORDER
                || command.source() == PricingRequestSource.REQUOTE)) {
            projectId = projectOfLines(customer.customerId(), command.lines());
        }
        PricingRequest.Draft draft = draftOf(user, customer.customerId(), projectId, command.source(),
                command.sourceQuoteRequestId(), command.requotedFromQuoteId(), command.requotedFromOrderId(),
                command.amendsOrderId(), command.batchCount(), command.requestedDeliveryDate(),
                command.deliveryDates(), command.deliveryAddressId(), command.salesNote(), command.lines(),
                command.belowMoqNote(), true);
        Instant now = clock.instant();
        String number = PricingRequest.number(BusinessCalendar.date(now), requests.nextNumberSequence());
        PricingRequest request = PricingRequest.create(Identifiers.newId(), number, draft, BusinessHours.standard(),
                policies.company().routeDueHours(), now);
        requests.save(request);
        queries.recordKey(command.requestId(), request.id());
        if (asked != null) {
            quoteRequests.closeProject(asked.id(), user.userId());
        }
        publishCreated(request, now);
        log.info("Pricing request {} confirmed for customer {} ({} line(s), {} batch(es))", number,
                customer.customerId(), request.lines().size(), request.batchCount());
        return new Confirmed(get(user, request.id()), true);
    }

    /**
     * The design project of a request that names no design request (a reorder, a requote of an order): the project its
     * lines' SKUs are designed in, because a quote is of one project (Quote.draft) and a line outside it is refused
     * (tg_quote_line_in_project). Only the customer's active SKUs are read: any other SKU is refused with its own error
     * by the lines' validation that follows. Null when no line has a SKU to read, which that validation refuses too.
     *
     * @throws BusinessException {@code PRICING_REQUEST_PROJECT_UNRESOLVED} when the lines are in several projects or in none
     */
    private UUID projectOfLines(UUID customerId, List<LineInput> lines) {
        List<String> skus = lines == null ? List.of() : lines.stream().map(LineInput::sku)
                .filter(sku -> sku != null && !sku.isBlank()).distinct().toList();
        if (skus.isEmpty()) {
            return null;
        }
        Set<String> owned = customerSkus.activeOwnedBy(customerId, skus);
        Map<String, SkuDesign> designs = skuDesigns.ofSkus(skus.stream().filter(owned::contains).toList());
        Set<UUID> projects = new java.util.LinkedHashSet<>();
        for (SkuDesign design : designs.values()) {
            if (design.projectId() != null) {
                projects.add(design.projectId());
            }
        }
        if (projects.size() != 1 && !owned.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_PROJECT_UNRESOLVED, "The lines are of "
                    + projects.size() + " design projects; a quote is of one", List.of(),
                    Map.of("projectIds", projects.stream().map(UUID::toString).toList()));
        }
        return projects.isEmpty() ? null : projects.iterator().next();
    }

    // ---- revising (§2.6) --------------------------------------------------------------------------------------------

    /**
     * Sales send a corrected request: a new revision AWAITING_ROUTE, the old one SUPERSEDED. A QUOTED request is revised
     * only while its quote is a draft or asked to change.
     */
    @Transactional
    public PricingRequestViews.Detail revise(CurrentUser user, UUID id, Revise command) {
        PricingRequest old = lockedReadable(user, id);
        ownership.requireMayActFor(user, old.customerId());
        requireVersion(old, command.version());
        PricingRequestQueries.LiveQuote quote = queries.liveQuotes(List.of(old.id())).get(old.id());
        boolean quoteStillDraft = quote != null && ("DRAFT".equals(quote.status())
                || "CHANGES_REQUESTED".equals(quote.status()));
        PricingRequest.Draft draft = draftOf(user, old.customerId(), old.projectId(), old.source(),
                old.sourceQuoteRequestId(), old.requotedFromQuoteId(), old.requotedFromOrderId(), old.amendsOrderId(),
                command.batchCount(), command.requestedDeliveryDate(), command.deliveryDates(),
                command.deliveryAddressId(), command.salesNote(), command.lines(), command.belowMoqNote(), true);
        Instant now = clock.instant();
        PricingRequest revision = old.revise(Identifiers.newId(), draft, command.revisionReason(), quoteStillDraft,
                BusinessHours.standard(), policies.company().routeDueHours(), now);
        requests.save(revision);
        requests.save(old);
        publishCreated(revision, now);
        log.info("Pricing request {} revised: revision {}", old.requestNumber(), revision.revisionNo());
        return get(user, revision.id());
    }

    /**
     * HOP-DONG-API 6.6: a customer's merge ask absorbed into a quote not converted - a revision of the quote's request
     * of source MERGE (naming the ask), with the lines planned over the quote's, back to the coordinator and costing. Its
     * batches and address are the request's; the delivery dates too, unless one has passed since. Called by the merge,
     * which holds the quote's lock (quote, then request).
     */
    @Transactional
    public PricingRequest reviseForMerge(CurrentUser user, UUID id, UUID mergeAskId, List<LineInput> lines,
                                         String reason) {
        PricingRequest old = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        LocalDate today = BusinessCalendar.date(clock.instant());
        boolean past = old.requestedDeliveryDate() != null && old.requestedDeliveryDate().isBefore(today)
                || old.deliveryDates().stream().anyMatch(d -> d != null && d.isBefore(today));
        PricingRequest.Draft draft = draftOf(user, old.customerId(), old.projectId(), PricingRequestSource.MERGE,
                mergeAskId, null, null, null, old.batchCount(), past ? null : old.requestedDeliveryDate(),
                past ? List.of() : old.deliveryDates(), old.address() == null ? null : old.address().addressId(),
                old.salesNote(), lines, old.belowMoqNote(), false);
        Instant now = clock.instant();
        PricingRequest revision = old.revise(Identifiers.newId(), draft, reason, true, BusinessHours.standard(),
                policies.company().routeDueHours(), now);
        requests.save(revision);
        requests.save(old);
        publishCreated(revision, now);
        log.info("Pricing request {} revised for merge ask {}: revision {}", old.requestNumber(), mergeAskId,
                revision.revisionNo());
        return revision;
    }

    // ---- cancelling and returning (§2.7, §2.8) ----------------------------------------------------------------------

    /**
     * Sales cancel the request, with a reason. One confirmed from a customer's design request opens that request again
     * in the same transaction (decision of 19/12/2026), so Sales confirm it anew; a revision superseded or a quoted
     * request is never cancelled, so neither reopens anything.
     */
    @Transactional
    public PricingRequestViews.Detail cancel(CurrentUser user, UUID id, long version, String reason) {
        PricingRequest request = lockedReadable(user, id);
        ownership.requireMayActFor(user, request.customerId());
        requireVersion(request, version);
        Instant now = clock.instant();
        request.cancel(reason, user.userId(), now);
        requests.save(request);
        if (request.source() == PricingRequestSource.QUOTE_REQUEST && request.sourceQuoteRequestId() != null) {
            // Decision of 19/12/2026: nothing answers the customer's design request any more - it is open again.
            quoteRequests.reopenProject(request.sourceQuoteRequestId());
        }
        events.publishEvent(new PricingRequestCancelled(request.id(), request.requestNumber(), request.customerId(),
                now));
        return get(user, id);
    }

    /**
     * Sent back to Sales from {@code step}: by the coordinator instead of confirming it feasible, by the Accountant from costing (the
     * controller holds each to its permission). Sales revise or cancel it.
     */
    @Transactional
    public PricingRequestViews.Detail returnToSales(CurrentUser user, UUID id, PricingRequest.Step step, long version,
                                                    String reason) {
        PricingRequest request = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        requireVersion(request, version);
        Instant now = clock.instant();
        request.returnToSales(step, reason, user.userId(), now);
        requests.save(request);
        events.publishEvent(new PricingRequestReturned(request.id(), request.requestNumber(), request.customerId(),
                step.name(), request.confirmedBy(), now));
        return get(user, id);
    }

    // ---- reminders --------------------------------------------------------------------------------------------------

    /**
     * The step reminders due now, each sent once ({@code *_reminded_at}, {@code *_overdue_notified_at} written in the
     * same transaction as the event): {@link PricingRequestStepDueSoon} within {@code lead} of the step's due time,
     * {@link PricingRequestStepOverdue} once it passed. At most {@code batch} requests, earliest due first; their rows
     * locked.
     */
    @Transactional
    public Notices sendNotices(Duration lead, int batch) {
        Instant now = clock.instant();
        int dueSoon = 0;
        int overdue = 0;
        for (UUID id : queries.noticesDue(now, now.plus(lead), batch)) {
            PricingRequest request = requests.findForUpdate(id).orElse(null);
            if (request == null || request.waitingStep().isEmpty()) {
                continue;
            }
            String step = request.waitingStep().get().name();
            Instant due = request.dueAt().orElseThrow();
            if (request.overdueNoticeNow(now)) {
                request.markOverdueNotified(now);
                events.publishEvent(new PricingRequestStepOverdue(request.id(), request.requestNumber(), step, due));
                overdue++;
            } else if (request.remindNow(now, lead)) {
                request.markReminded(now);
                events.publishEvent(new PricingRequestStepDueSoon(request.id(), request.requestNumber(), step, due));
                dueSoon++;
            } else {
                continue;
            }
            requests.save(request);
        }
        return new Notices(dueSoon, overdue);
    }

    // ---- shared -----------------------------------------------------------------------------------------------------

    /** The request under its row lock, read only by someone who may read it (else 404). */
    PricingRequest lockedReadable(CurrentUser user, UUID id) {
        PricingRequest request = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        if (!reads.mayRead(user, request.customerId())) {
            throw notFound();
        }
        return request;
    }

    static void requireVersion(PricingRequest request, long version) {
        if (request.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Pricing request " + request.requestNumber()
                    + " changed since it was read (version " + request.version() + ")");
        }
    }

    static BusinessException notFound() {
        return new BusinessException(ErrorCode.PRICING_REQUEST_NOT_FOUND);
    }

    private void publishCreated(PricingRequest request, Instant now) {
        events.publishEvent(new PricingRequestCreated(request.id(), request.requestNumber(), request.revisionNo(),
                request.customerId(), request.source().name(), request.sourceQuoteRequestId(), request.routeDueAt(),
                now));
    }

    private void requireReachable(CurrentUser user, UUID customerId) {
        if (!reads.mayRead(user, customerId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    private static void requireActive(CustomerSummary customer) {
        if (!"ACTIVE".equals(customer.status())) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_ACTIVE, "Customer " + customer.customerId() + " is "
                    + customer.status() + "; pricing requests are for ACTIVE customers");
        }
    }

    private static void requireOpenAndApproved(QuoteRequests.ProjectRequest asked) {
        if (!"OPEN".equals(asked.status())) {
            throw sourceInvalid("REQUEST_CLOSED", "The design request is closed", Map.of());
        }
        if (asked.mergePending()) {
            throw sourceInvalid("MERGE_PENDING", "The design request asks to merge into a quote: merge or decline it",
                    Map.of());
        }
        List<String> waiting = asked.lines().stream().filter(l -> !l.approved() || l.customerSku() == null)
                .map(l -> l.designId().toString()).toList();
        if (!waiting.isEmpty()) {
            throw sourceInvalid("DESIGN_NOT_APPROVED", waiting.size() + " design(s) of the request are not approved",
                    Map.of("designIds", waiting));
        }
    }

    /** The order a supplement amends: one the caller may read, still amendable (SupplementRules). */
    private Order amendable(CurrentUser user, UUID orderId) {
        Order order = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        requireReachable(user, order.customerId());
        SalesContract live = contracts.findLiveByOrderId(order.id().value()).orElse(null);
        String refusal = SupplementRules.refusal(order, live == null ? null : live.status());
        if (refusal != null) {
            throw sourceInvalid("ORDER_NOT_AMENDABLE", "Order " + order.orderNumber().value() + " can no longer be "
                    + "amended (" + refusal + ")", Map.of("orderReason", refusal));
        }
        return order;
    }

    private static BusinessException sourceInvalid(String reason, String message, Map<String, Object> more) {
        Map<String, Object> details = new HashMap<>(more);
        details.put("reason", reason);
        return new BusinessException(ErrorCode.PRICING_REQUEST_SOURCE_INVALID, message, List.of(), details);
    }

    private static <T> T required(T value, String field) {
        if (value == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, field + " is required for this source",
                    List.of(FieldError.of(field, "required")));
        }
        return value;
    }

    /**
     * The draft of what Sales confirm: each line the customer's own active SKU, at its design's approved snapshot and
     * its carton; the dates not past; the address snapshot from the customer's book.
     */
    private PricingRequest.Draft draftOf(CurrentUser user, UUID customerId, UUID projectId,
                                         PricingRequestSource source, UUID quoteRequestId, UUID fromQuoteId,
                                         UUID fromOrderId, UUID amendsOrderId, int batchCount,
                                         LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates,
                                         UUID addressId, String salesNote, List<LineInput> input,
                                         String belowMoqNote, boolean noteRequired) {
        List<LineInput> lines = input == null ? List.of() : input;
        if (lines.isEmpty() || lines.size() > 50) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_LINES_INVALID, "A request has 1 to 50 lines",
                    List.of(FieldError.of("lines", "1 to 50 lines")));
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<FieldError> past = new ArrayList<>();
        if (requestedDeliveryDate != null && requestedDeliveryDate.isBefore(today)) {
            past.add(FieldError.of("requestedDeliveryDate", "not a past day"));
        }
        List<LocalDate> dates = deliveryDates == null ? List.of() : deliveryDates;
        for (int k = 0; k < dates.size(); k++) {
            if (dates.get(k) != null && dates.get(k).isBefore(today)) {
                past.add(FieldError.of("deliveryDates[" + k + "]", "not a past day"));
            }
        }
        if (!past.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A delivery date is past", past);
        }
        List<String> skus = new ArrayList<>();
        List<FieldError> missing = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String sku = lines.get(i).sku() == null ? null : lines.get(i).sku().strip();
            if (sku == null || sku.isEmpty()) {
                missing.add(FieldError.of("lines[" + i + "].sku", "required"));
            }
            skus.add(sku);
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_LINES_INVALID, "A line names its SKU", missing);
        }
        List<String> distinct = skus.stream().distinct().toList();
        Set<String> active = customerSkus.activeOwnedBy(customerId, distinct);
        List<String> inactive = distinct.stream().filter(sku -> !active.contains(sku)).toList();
        if (!inactive.isEmpty()) {
            throw new BusinessException(ErrorCode.SKU_NOT_ACTIVE, "Not an active SKU of the customer: "
                    + String.join(", ", inactive), List.of(), Map.of("skus", inactive));
        }
        Map<String, CustomerSku> found = customerSkus.findAll(distinct);
        Map<String, SkuDesign> designs = skuDesigns.ofSkus(distinct);
        Map<String, UomConversion> cartons = cartonsOf(distinct);
        List<FieldError> faults = new ArrayList<>();
        List<PricingRequest.LineDraft> drafts = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            LineInput line = lines.get(i);
            String sku = skus.get(i);
            CustomerSku customerSku = found.get(sku);
            UomConversion carton = cartons.get(sku);
            if (customerSku == null || customerSku.designSnapshotId() == null) {
                faults.add(FieldError.of("lines[" + i + "].sku", sku + " has no approved design"));
                continue;
            }
            if (carton == null) {
                faults.add(FieldError.of("lines[" + i + "].sku", sku + " has no single carton unit"));
                continue;
            }
            SkuDesign design = designs.get(sku);
            drafts.add(new PricingRequest.LineDraft(Identifiers.newId(), customerSku.id(), sku,
                    customerSku.designSnapshotId(), design == null ? line.designId() : design.designId(),
                    carton.id(), carton.factor(), line.cartons(), line.batchCartons() == null ? List.of()
                    : line.batchCartons(), source == PricingRequestSource.SUPPLEMENT ? line.amendsOrderLineId() : null));
        }
        if (!faults.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_LINES_INVALID, faults.getFirst().message(), faults);
        }
        // Owner 18/12/2026: below the MOQ is let through with a note; a merge the customer asked for carries the note
        // the request had and is never refused for it.
        Map<String, Integer> moqs = moqsOf(found);
        List<String> belowMoq = !noteRequired ? List.of() : drafts.stream()
                .filter(d -> moqs.containsKey(d.sku()) && d.cartons() < moqs.get(d.sku()))
                .map(PricingRequest.LineDraft::sku).distinct().toList();
        PricingDeliveryAddress address = addresses.snapshot(customerId, addressId);
        return new PricingRequest.Draft(customerId, projectId, source, quoteRequestId, fromQuoteId, fromOrderId,
                amendsOrderId, batchCount, requestedDeliveryDate, dates, address, salesNote, drafts, user.userId(),
                belowMoqNote, belowMoq);
    }

    /**
     * Each SKU's minimum order quantity, in cartons: the first break of the standard price of the catalogue variant it
     * was drawn on ({@code CatalogService.standardPrice}, the reference a quote of it starts from). A SKU whose variant
     * has no standard price has no MOQ and is never below it.
     */
    private Map<String, Integer> moqsOf(Map<String, CustomerSku> skus) {
        Map<String, Integer> moqs = new HashMap<>();
        skus.forEach((code, sku) -> {
            if (sku != null && sku.sourceSku() != null) {
                catalog.standardPrice(sku.sourceSku()).ifPresent(price -> moqs.put(code, price.moq()));
            }
        });
        return moqs;
    }

    private Map<String, UomConversion> cartonsOf(List<String> skus) {
        Map<String, UomConversion> cartons = new HashMap<>();
        if (skus.isEmpty()) {
            return cartons;
        }
        units.conversionsOf(skus.stream().map(Sku::new).toList()).forEach((sku, list) ->
                UomConversion.cartonOf(list).ifPresent(carton -> cartons.put(sku, carton)));
        return cartons;
    }

    /** A line of {@code request} by id, for the services of the other steps. */
    static PricingRequestLine lineOf(PricingRequest request, UUID lineId) {
        return request.line(lineId).orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                "Line " + lineId + " is not of pricing request " + request.requestNumber()));
    }
}
