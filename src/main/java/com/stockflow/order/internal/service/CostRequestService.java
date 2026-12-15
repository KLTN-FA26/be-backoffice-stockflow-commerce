package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.contracts.CostRequestDueSoon;
import com.stockflow.contracts.CostRequestOpened;
import com.stockflow.contracts.CostRequestOverdue;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.QuotesFromRequests;
import com.stockflow.order.internal.domain.CostRequest;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.entity.CostRequestJpaEntity;
import com.stockflow.order.internal.entity.CostRequestSourceJpaEntity;
import com.stockflow.order.internal.repository.CostRequestJpaRepository;
import com.stockflow.order.internal.repository.CostRequestPersistenceMapper;
import com.stockflow.order.internal.repository.CostRequestSourceJpaRepository;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The pricing requests - the Accountant's queue "waiting for a cost" (ADR-0021; KE-HOACH 3.6; BR-Q20, BR-Q21; THIET-KE
 * c.8, k.2).
 *
 * <p><b>Opened by the system</b> for the approved designs of a customer's quote request whose SKU has no cost sheet in
 * force pricing the cartons asked ({@link #followQuoteRequest}, {@link #followDesignApproved}); <b>by Sales</b>
 * ({@link #ask}). One OPEN request per SKU: a further reason joins it as a source. A quote request is followed as it is
 * now, read through {@code design :: api}, whatever event told of it - asked, changed, a design approved, closed - so a
 * late or repeated event converges on the same rows. Closing a quote request is not cancelling it: Sales drawing the
 * quote closes it too (SOAT-THIET-KE #2), so its sources then name the quote drawn from it and stay; only a request
 * closed with no quote, or the drawn quote cancelled ({@link #withdrawQuote}), withdraws them. A request left with no
 * live source is cancelled; one whose cartons the sheet in force prices is fulfilled.</p>
 *
 * <p><b>Fulfilled</b> in the transaction that saves a cost sheet covering every carton count asked
 * ({@link #fulfilWith}, called by {@code CostSheetService.enter}); a sheet that leaves a count out keeps it OPEN and the
 * queue shows what is still missing.</p>
 *
 * <p><b>Lock order</b> (KE-HOACH 5.2): {@value #QUOTE_REQUEST_LOCK}&lt;id&gt; (sorted), {@value #QUOTE_LOCK}&lt;id&gt;,
 * then the {@code cost-sheet:<sku>} advisory locks, sorted by SKU, then the requests {@code FOR UPDATE} - the last two
 * in the order a cost sheet's save takes them, so the two never wait on each other the other way round. Nothing here locks a quote, an order or a design row. The list reads a fixed number of statements whatever
 * its page size.</p>
 */
@Service
public class CostRequestService {

    /** The advisory lock a SKU's cost sheet and its pricing request are written under (CostSheetService's key). */
    static final String LOCK = "cost-sheet:";

    /**
     * The advisory lock a quote request's sources are followed under: two deliveries about one quote request (asked,
     * then closed) read it and write its sources one after the other, so a stale read never reopens what the later one
     * withdrew.
     */
    static final String QUOTE_REQUEST_LOCK = "cost-request-quote-request:";

    /**
     * The advisory lock of the sources naming a quote: taken before its status is read by whoever names it, and by
     * {@link #withdrawQuote} - so a source naming a quote is never written after its cancellation was followed.
     */
    static final String QUOTE_LOCK = "cost-request-quote:";

    /** What Sales ask for (THIET-KE k.2 {@code POST /cost-requests}). */
    public record AskCommand(String sku, List<Integer> cartons, UUID quoteId) {
    }

    /** The queue's filters; null: no filter. {@code overdue} applies to OPEN requests. */
    public record Filter(CostRequest.Status status, Boolean overdue, UUID customerId) {
    }

    public record RevisionOfView(UUID customerSkuId, String sku) {
    }

    public record SourceView(UUID id, CostRequest.SourceKind kind, UUID quoteRequestId, UUID quoteId,
                             List<Integer> cartons, UUID requestedBy, String requestedByName, Instant requestedAt,
                             Instant withdrawnAt) {
    }

    /**
     * A pricing request as the queue shows it. {@code cartons}: what its live sources ask; {@code missingCartons}: of
     * those, what the SKU's sheet in force does not price today (empty once fulfilled or cancelled). No cost: Sales
     * read it too.
     */
    public record RequestView(UUID id, String sku, UUID customerSkuId, UUID customerId, String customerName,
                              List<Integer> cartons, List<Integer> missingCartons, RevisionOfView revisionOf,
                              List<SourceView> sources, Instant openedAt, Instant dueAt, boolean overdue,
                              CostRequest.Status status, Instant fulfilledAt, Instant cancelledAt,
                              CostRequest.CancelKind cancelKind, String cancelReason, long version) {
    }

    /** What one run of the reminder sent. */
    public record Notices(int dueSoon, int overdue) {
    }

    private final CostRequestJpaRepository requests;
    private final CostRequestSourceJpaRepository sources;
    private final SkuCostSheetJpaRepository sheets;
    private final MarginPolicyReader policies;
    private final CustomerSkus customerSkus;
    private final SkuRevisions revisions;
    private final QuoteRequests quoteRequests;
    private final QuoteRepository quotes;
    private final CustomerOwnership ownership;
    private final SalesReach reach;
    private final CustomerService customers;
    private final IdentityService identity;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    CostRequestService(CostRequestJpaRepository requests, CostRequestSourceJpaRepository sources,
                       SkuCostSheetJpaRepository sheets, MarginPolicyReader policies, CustomerSkus customerSkus,
                       SkuRevisions revisions, QuoteRequests quoteRequests, QuoteRepository quotes,
                       CustomerOwnership ownership, SalesReach reach, CustomerService customers,
                       IdentityService identity, ApplicationEventPublisher events, Clock clock) {
        this.requests = requests;
        this.sources = sources;
        this.sheets = sheets;
        this.policies = policies;
        this.customerSkus = customerSkus;
        this.revisions = revisions;
        this.quoteRequests = quoteRequests;
        this.quotes = quotes;
        this.ownership = ownership;
        this.reach = reach;
        this.customers = customers;
        this.identity = identity;
        this.events = events;
        this.clock = clock;
    }

    // ---- the system's sources --------------------------------------------------------------------------------------

    /**
     * The customer's quote request {@code quoteRequestId} as it is now (KE-HOACH 3.6; THIET-KE c.8): while OPEN, every
     * approved design on it with a SKU asks its cartons - a request opens for a SKU whose sheet in force does not price
     * them, or the open one takes them; a design no longer on it withdraws its source. CLOSED with a quote drawn from it
     * (or merged into one), its sources name that quote and stay; CLOSED with none, they are withdrawn and a request
     * left with no source is cancelled ({@code REQUEST_CLOSED}).
     */
    @Transactional
    public void followQuoteRequest(UUID quoteRequestId) {
        follow(List.of(Objects.requireNonNull(quoteRequestId, "quoteRequestId")));
    }

    /**
     * A design was approved (KE-HOACH 3.6, 4.2): every open quote request naming it is followed again, its new SKU
     * among the rest - their locks taken together, sorted, before anything is written.
     */
    @Transactional
    public void followDesignApproved(UUID designId) {
        follow(quoteRequests.openProjectRequestsOf(Objects.requireNonNull(designId, "designId")));
    }

    /**
     * The quote {@code quoteId} was cancelled (THIET-KE c.8): every live source naming it - the quote request's it was
     * drawn from, Sales' asks from it, a requote's - is withdrawn, and a request left with no source is cancelled
     * ({@code REQUEST_CLOSED}).
     */
    @Transactional
    public void withdrawQuote(UUID quoteId) {
        sheets.lockKey(QUOTE_LOCK + Objects.requireNonNull(quoteId, "quoteId"));
        List<UUID> ids = sources.requestsLiveForQuote(quoteId);
        if (ids.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        lockSkus(new TreeSet<>(requests.skusOf(ids)));
        Map<String, CostSheet> inForce = sheetsInForce(requests.skusOf(ids));
        for (Loaded loaded : load(requests.findOpenForUpdate(ids))) {
            loaded.request.withdrawWhere(s -> quoteId.equals(s.quoteId()), now);
            settle(loaded.request, inForce.get(loaded.request.sku().sku()), now);
            save(loaded);
        }
    }

    /**
     * The SKU was retired (KE-HOACH 6, "SKU bị ngừng"): its open request is cancelled ({@code SKU_RETIRED}), every
     * source with it. Nothing open: nothing to do. Called by the listener of {@code CustomerSkuStatusChanged} (status
     * {@code OBSOLETE}); idempotent, as the event may be delivered again.
     */
    @Transactional
    public void cancelForRetiredSku(UUID customerSkuId, String sku) {
        Objects.requireNonNull(customerSkuId, "customerSkuId");
        lockSkus(new TreeSet<>(List.of(Objects.requireNonNull(sku, "sku"))));
        requests.findOpenForUpdate(customerSkuId).ifPresent(row -> {
            Loaded loaded = load(List.of(row)).get(0);
            loaded.request.cancel(CostRequest.CancelKind.SKU_RETIRED, null, clock.instant());
            save(loaded);
        });
    }

    /**
     * BR-Q21: {@code sheet}, just saved for its SKU, answers the SKU's open request when it prices every carton count
     * asked - FULFILLED in the cost sheet's transaction; otherwise the request stays OPEN with what is still missing.
     * The ids answered (none or one), for {@code CostSheetPublished}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> fulfilWith(CostSheet sheet, Instant at) {
        lockSkus(new TreeSet<>(List.of(sheet.sku())));
        Optional<CostRequestJpaEntity> open = requests.findOpenForUpdate(sheet.customerSkuId());
        if (open.isEmpty()) {
            return List.of();
        }
        Loaded loaded = load(List.of(open.get())).get(0);
        LocalDate day = BusinessCalendar.date(at);
        if (!loaded.request.coveredBy(Optional.of(sheet), day)) {
            return List.of();
        }
        loaded.request.fulfil(sheet, day, at);
        save(loaded);
        return List.of(loaded.request.id());
    }

    // ---- Sales ------------------------------------------------------------------------------------------------------

    /**
     * Sales ask for a cost of a SKU of a customer they act for (14 BR-25), for some carton counts, from a draft quote or
     * not: the SKU's open request takes the ask, or one opens. Cartons the sheet in force already prices are answered at
     * once - the request comes back FULFILLED by that sheet.
     *
     * @throws BusinessException 404 {@code CUSTOMER_SKU_NOT_FOUND}; 409 {@code CUSTOMER_OWNED_BY_OTHER_SALES};
     *         409 {@code COST_SHEET_SKU_INACTIVE} for a SKU not ACTIVE; 400 {@code VALIDATION_FAILED} for no carton
     *         count or one below 1; 404 {@code NOT_FOUND} for a quote that is not the SKU customer's; 409
     *         {@code INVALID_QUOTE_TRANSITION} for a cancelled quote
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "cost-request", resourceId = "#result?.id()")
    public RequestView ask(CurrentUser user, AskCommand command) {
        String code = command.sku() == null ? "" : command.sku().strip();
        CustomerSku sku = customerSkus.find(code).orElseThrow(() -> new BusinessException(
                ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + code + " not found"));
        ownership.requireMayActFor(user, sku.ownerCustomerId());
        if (!"ACTIVE".equals(sku.status())) {
            throw new BusinessException(ErrorCode.COST_SHEET_SKU_INACTIVE,
                    "Customer SKU " + sku.sku() + " is " + sku.status(), List.of(),
                    Map.<String, Object>of("sku", sku.sku()));
        }
        List<Integer> cartons = command.cartons() == null ? List.of() : command.cartons();
        if (cartons.isEmpty() || cartons.stream().anyMatch(c -> c == null || c < 1)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Name at least one carton count, each 1 or more");
        }
        if (command.quoteId() != null) {
            sheets.lockKey(QUOTE_LOCK + command.quoteId());
            Quote quote = quotes.findById(command.quoteId())
                    .filter(q -> q.customerId().equals(sku.ownerCustomerId()))
                    .orElseThrow(() -> new NotFoundException("quote", command.quoteId()));
            if (quote.status() == QuoteStatus.CANCELLED) {
                throw new BusinessException(ErrorCode.INVALID_QUOTE_TRANSITION,
                        "Quote " + quote.quoteNumber() + " is cancelled");
            }
        }
        Instant now = clock.instant();
        lockSkus(new TreeSet<>(List.of(sku.sku())));
        CostRequest.Source ask = CostRequest.Source.salesAsk(Identifiers.newId(), command.quoteId(), cartons,
                user.userId(), now);
        Optional<CostRequestJpaEntity> open = requests.findOpenForUpdate(sku.id());
        Loaded loaded;
        if (open.isPresent()) {
            loaded = load(List.of(open.get())).get(0);
            loaded.request.add(ask);
        } else {
            loaded = opened(sku, ask, now);
        }
        settle(loaded.request, sheetsInForce(List.of(sku.sku())).get(sku.sku()), now);
        save(loaded);
        announceIfOpened(loaded);
        return views(List.of(loaded.row)).get(0);
    }

    /**
     * Sales cancel a request of a customer they act for, saying why ({@code BY_SALES}): every source is withdrawn with
     * it.
     *
     * @throws BusinessException 404 {@code NOT_FOUND}; 409 {@code CUSTOMER_OWNED_BY_OTHER_SALES};
     *         409 {@code COST_REQUEST_NOT_OPEN} once priced or cancelled; 409 {@code OPTIMISTIC_LOCK} for a version
     *         that is not the request's; 400 {@code VALIDATION_FAILED} without a reason
     */
    @Transactional
    @Auditable(action = AuditAction.TRANSITION, resourceType = "cost-request", resourceId = "#id")
    public RequestView cancel(CurrentUser user, UUID id, long version, String reason) {
        CostRequestJpaEntity peek = requests.findById(id).orElseThrow(() -> new NotFoundException("cost-request", id));
        ownership.requireMayActFor(user, peek.getCustomerId());
        lockSkus(new TreeSet<>(List.of(peek.getSku())));
        CostRequestJpaEntity row = requests.findByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("cost-request", id));
        Loaded loaded = load(List.of(row)).get(0);
        if (loaded.request.status() == CostRequest.Status.OPEN && row.getVersion() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Pricing request " + id + " changed since it was "
                    + "read");
        }
        loaded.request.cancel(CostRequest.CancelKind.BY_SALES, reason, clock.instant());
        save(loaded);
        return views(List.of(loaded.row)).get(0);
    }

    /**
     * The queue (THIET-KE k.2), filtered: every request for whoever reads the cost sheets (the Accountant, the Sales
     * Manager, the administrator); for Sales Staff, those of the customers they act for (14 BR-25: owned, covered, or
     * owned by nobody working). A fixed number of statements whatever the page size.
     */
    @Transactional(readOnly = true)
    public Page<RequestView> list(CurrentUser user, Filter filter, Pageable pageable) {
        Set<UUID> reachable = reachableCustomers(user);
        if (reachable != null && reachable.isEmpty()) {
            return new PageImpl<>(List.of(), pageable, 0);
        }
        Instant now = clock.instant();
        Specification<CostRequestJpaEntity> spec = Specs.<CostRequestJpaEntity>eq("status",
                        filter.status() == null ? null : filter.status().name())
                .and(Specs.eq("customerId", filter.customerId()))
                .and(overdue(filter.overdue(), now));
        if (reachable != null) {
            spec = spec.and(Specs.in("customerId", reachable));
        }
        Page<CostRequestJpaEntity> page = requests.findAll(spec, pageable);
        if (page.isEmpty()) {
            return new PageImpl<>(List.of(), pageable, page.getTotalElements());
        }
        return new PageImpl<>(views(page.getContent()), pageable, page.getTotalElements());
    }

    /**
     * The pricing requests a quote request asks (KE-HOACH 3.2c T3b; THIET-KE k.2 {@code by-quote-request}): every
     * request one of its live sources names, the open ones first, then by SKU - the Accountant's one screen for the
     * whole quote request, each SKU still saved on its own. For whoever reads the cost sheets; a fixed number of
     * statements.
     */
    @Transactional(readOnly = true)
    public List<RequestView> ofQuoteRequest(UUID quoteRequestId) {
        List<UUID> ids = sources.requestsLiveForQuoteRequest(Objects.requireNonNull(quoteRequestId, "quoteRequestId"));
        if (ids.isEmpty()) {
            return List.of();
        }
        List<CostRequestJpaEntity> rows = new ArrayList<>(requests.findAllById(ids));
        rows.sort(Comparator.comparing(
                        (CostRequestJpaEntity r) -> !CostRequest.Status.OPEN.name().equals(r.getStatus()))
                .thenComparing(CostRequestJpaEntity::getSku));
        return views(rows);
    }

    // ---- reminders --------------------------------------------------------------------------------------------------

    /**
     * BR-Q20: the reminders due now, each sent once - {@link CostRequestDueSoon} within {@code lead} of the due time,
     * {@link CostRequestOverdue} once it passed (a request found already overdue gets only the latter). At most
     * {@code batch} requests, earliest due first; their rows locked, never an advisory lock.
     */
    @Transactional
    public Notices sendNotices(Duration lead, int batch) {
        Instant now = clock.instant();
        int dueSoon = 0;
        int overdue = 0;
        for (CostRequestJpaEntity row : requests.findNoticesDueForUpdate(now, now.plus(lead),
                PageRequest.of(0, batch))) {
            CostRequest request = CostRequestPersistenceMapper.toDomain(row, List.of());
            if (request.overdueNoticeNow(now)) {
                request.markOverdueNotified(now);
                events.publishEvent(new CostRequestOverdue(request.id(), request.sku().sku(),
                        request.sku().customerId(), request.dueAt()));
                overdue++;
            } else if (request.remindNow(now, lead)) {
                request.markReminded(now);
                events.publishEvent(new CostRequestDueSoon(request.id(), request.sku().sku(),
                        request.sku().customerId(), request.dueAt()));
                dueSoon++;
            } else {
                continue;
            }
            CostRequestPersistenceMapper.apply(request, row);
        }
        return new Notices(dueSoon, overdue);
    }

    // ---- following quote requests -----------------------------------------------------------------------------------

    /** What a quote request asks now: the cartons of each SKU, the quote drawn from it, whose it is. */
    private record Plan(UUID quoteRequestId, UUID customerId, Map<String, SortedSet<Integer>> wanted, UUID drawnQuoteId,
                        List<UUID> liveRequestIds) {
    }

    private void follow(Collection<UUID> quoteRequestIds) {
        if (quoteRequestIds.isEmpty()) {
            return;
        }
        List<UUID> ordered = quoteRequestIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
        ordered.forEach(id -> sheets.lockKey(QUOTE_REQUEST_LOCK + id));
        List<Plan> plans = ordered.stream().map(this::plan).toList();
        SortedSet<String> skus = new TreeSet<>();
        for (Plan plan : plans) {
            skus.addAll(plan.wanted().keySet());
            if (!plan.liveRequestIds().isEmpty()) {
                skus.addAll(requests.skusOf(plan.liveRequestIds()));
            }
        }
        lockSkus(skus);
        Map<String, CostSheet> inForce = sheetsInForce(skus);
        Map<String, CustomerSku> known = customerSkus.findAll(skus);
        Instant now = clock.instant();
        plans.forEach(plan -> apply(plan, inForce, known, now));
    }

    private Plan plan(UUID quoteRequestId) {
        Optional<QuoteRequests.ProjectRequest> found = quoteRequests.projectRequest(quoteRequestId);
        List<UUID> live = sources.requestsLiveForQuoteRequest(quoteRequestId);
        if (found.isEmpty()) {
            return new Plan(quoteRequestId, null, Map.of(), null, live);
        }
        QuoteRequests.ProjectRequest request = found.get();
        boolean open = "OPEN".equals(request.status());
        UUID drawn = open ? null : drawnFrom(request).orElse(null);
        Map<String, SortedSet<Integer>> wanted = new TreeMap<>();
        if (open || drawn != null) {
            for (QuoteRequests.ProjectLine line : request.lines()) {
                if (line.approved() && line.customerSku() != null && line.cartons() >= 1) {
                    wanted.computeIfAbsent(line.customerSku(), k -> new TreeSet<>()).add(line.cartons());
                }
            }
        }
        return new Plan(quoteRequestId, request.customerId(), wanted, drawn, live);
    }

    /**
     * The quote that answered a closed request: the one merged into (a merge ask), else the one drawn from it - not
     * cancelled. Empty: it closed without a quote (Sales closed it, the customer emptied it, the merge was declined).
     */
    private Optional<UUID> drawnFrom(QuoteRequests.ProjectRequest request) {
        Optional<UUID> answered = request.merge() != null && "ABSORBED".equals(request.merge().state())
                ? Optional.ofNullable(request.merge().mergedIntoQuoteId())
                : quotes.findByRequestId(QuotesFromRequests.requestKeyOf(QuotesFromRequests.Scope.PROJECT,
                        request.id())).map(Quote::id);
        if (answered.isEmpty()) {
            return Optional.empty();
        }
        // Its status read under the quote's lock: a cancellation committed before is seen, one followed after sees
        // the sources written here.
        sheets.lockKey(QUOTE_LOCK + answered.get());
        return quotes.findById(answered.get()).filter(q -> q.status() != QuoteStatus.CANCELLED).map(Quote::id);
    }

    private void apply(Plan plan, Map<String, CostSheet> inForce, Map<String, CustomerSku> known, Instant now) {
        LocalDate today = BusinessCalendar.date(now);
        Map<UUID, Loaded> bySku = new HashMap<>();
        if (!plan.liveRequestIds().isEmpty()) {
            for (Loaded loaded : load(requests.findOpenForUpdate(plan.liveRequestIds()))) {
                bySku.put(loaded.request.sku().customerSkuId(), loaded);
            }
        }
        // A SKU no longer asked (its design left the request, or the request closed with no quote): withdrawn.
        for (Loaded loaded : bySku.values()) {
            if (!wanted(plan, known, loaded.request.sku().sku())) {
                loaded.request.withdrawWhere(s -> plan.quoteRequestId().equals(s.quoteRequestId()), now);
                settle(loaded.request, inForce.get(loaded.request.sku().sku()), now);
                save(loaded);
            }
        }
        for (Map.Entry<String, SortedSet<Integer>> asked : plan.wanted().entrySet()) {
            if (!wanted(plan, known, asked.getKey())) {
                continue;
            }
            CustomerSku sku = known.get(asked.getKey());
            Optional<CostSheet> sheet = Optional.ofNullable(inForce.get(sku.sku()));
            Loaded loaded = bySku.get(sku.id());
            if (loaded == null) {
                loaded = requests.findOpenForUpdate(sku.id()).map(row -> load(List.of(row)).get(0)).orElse(null);
            }
            if (loaded != null) {
                Optional<CostRequest.Source> source = loaded.request.sourceOfQuoteRequest(plan.quoteRequestId());
                if (source.isPresent()) {
                    if (!source.get().live()) {
                        // uk_cost_request_source_request: the quote request had its say on this request and took it
                        // back; it cannot name it again while the request stays open for other reasons.
                        continue;
                    }
                    loaded.request.followQuoteRequest(plan.quoteRequestId(), asked.getValue(), plan.drawnQuoteId());
                } else if (!CostRequest.missing(asked.getValue(), sheet, today).isEmpty()) {
                    loaded.request.add(CostRequest.Source.quoteRequest(Identifiers.newId(), plan.quoteRequestId(),
                            plan.drawnQuoteId(), asked.getValue(), now));
                } else {
                    continue;
                }
                settle(loaded.request, sheet.orElse(null), now);
                save(loaded);
            } else if (!CostRequest.missing(asked.getValue(), sheet, today).isEmpty()) {
                Loaded opened = opened(sku, CostRequest.Source.quoteRequest(Identifiers.newId(),
                        plan.quoteRequestId(), plan.drawnQuoteId(), asked.getValue(), now), now);
                save(opened);
                announceIfOpened(opened);
            }
        }
    }

    /** Whether the plan still asks for {@code sku}: on it, an ACTIVE SKU of the request's own customer. */
    private static boolean wanted(Plan plan, Map<String, CustomerSku> known, String sku) {
        CustomerSku found = known.get(sku);
        return plan.wanted().containsKey(sku) && found != null && "ACTIVE".equals(found.status())
                && found.ownerCustomerId().equals(plan.customerId());
    }

    // ---- shared steps -----------------------------------------------------------------------------------------------

    /** A request loaded with its rows: what {@link #save} writes back. */
    private static final class Loaded {
        private CostRequestJpaEntity row;
        private final List<CostRequestSourceJpaEntity> sourceRows;
        private final CostRequest request;
        private final boolean opened;

        private Loaded(CostRequestJpaEntity row, List<CostRequestSourceJpaEntity> sourceRows, CostRequest request,
                       boolean opened) {
            this.row = row;
            this.sourceRows = sourceRows;
            this.request = request;
            this.opened = opened;
        }
    }

    private List<Loaded> load(List<CostRequestJpaEntity> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<CostRequestSourceJpaEntity> all = sources.findOfRequests(rows.stream().map(CostRequestJpaEntity::getId)
                .toList());
        List<Loaded> loaded = new ArrayList<>(rows.size());
        for (CostRequestJpaEntity row : rows) {
            List<CostRequestSourceJpaEntity> own = all.stream().filter(s -> s.getCostRequestId().equals(row.getId()))
                    .collect(Collectors.toCollection(ArrayList::new));
            loaded.add(new Loaded(row, own, CostRequestPersistenceMapper.toDomain(row, own), false));
        }
        return loaded;
    }

    /**
     * A new request for {@code sku}, due {@code cost_request_due_hours} working hours on (BusinessHours.standard(),
     * the policy's setting), marked "revision of" the SKU its design revises.
     */
    private Loaded opened(CustomerSku sku, CostRequest.Source first, Instant now) {
        CostRequest.RevisionOf revisionOf = revisions.parentOf(sku)
                .map(parent -> new CostRequest.RevisionOf(parent.id(), parent.sku())).orElse(null);
        Instant due = BusinessHours.standard().plusWorkingHours(now, policies.company().costRequestDueHours());
        CostRequest request = CostRequest.open(Identifiers.newId(),
                new CostRequest.SkuFacts(sku.id(), sku.sku(), sku.ownerCustomerId()), revisionOf, first, now, due);
        return new Loaded(null, new ArrayList<>(), request, true);
    }

    /**
     * After a change: a request with no live source left is cancelled ({@code REQUEST_CLOSED}); one the sheet in force
     * prices in full is fulfilled by it.
     */
    private void settle(CostRequest request, CostSheet inForce, Instant now) {
        if (request.status() != CostRequest.Status.OPEN) {
            return;
        }
        if (!request.hasLiveSource()) {
            request.cancel(CostRequest.CancelKind.REQUEST_CLOSED, null, now);
            return;
        }
        LocalDate day = BusinessCalendar.date(now);
        if (inForce != null && request.coveredBy(Optional.of(inForce), day)) {
            request.fulfil(inForce, day, now);
        }
    }

    /**
     * The request's rows written back: a new one inserted OPEN first and flushed (its sources' foreign key, and
     * {@code tg_cost_request_check}, which takes no other insert), then its sources, then what happened to it.
     */
    private void save(Loaded loaded) {
        if (loaded.row == null) {
            loaded.row = requests.saveAndFlush(CostRequestPersistenceMapper.toNewRow(loaded.request));
        }
        List<CostRequestSourceJpaEntity> added = CostRequestPersistenceMapper.sourceRows(loaded.request,
                loaded.sourceRows);
        if (!added.isEmpty()) {
            sources.saveAll(added);
            loaded.sourceRows.addAll(added);
        }
        CostRequestPersistenceMapper.apply(loaded.request, loaded.row);
        requests.saveAndFlush(loaded.row);
    }

    /** A request that opened and is still open tells the Accountant (after commit). */
    private void announceIfOpened(Loaded loaded) {
        if (!loaded.opened || loaded.request.status() != CostRequest.Status.OPEN) {
            return;
        }
        CostRequest request = loaded.request;
        events.publishEvent(new CostRequestOpened(request.id(), request.sku().sku(), request.sku().customerId(),
                List.copyOf(request.cartons()), request.dueAt(), request.sources().get(0).kind().name()));
    }

    private void lockSkus(SortedSet<String> skus) {
        skus.forEach(sku -> sheets.lockKey(LOCK + sku));
    }

    private Map<String, CostSheet> sheetsInForce(Collection<String> skus) {
        if (skus.isEmpty()) {
            return Map.of();
        }
        return sheets.findActiveWithBreaks(Set.copyOf(skus)).stream().map(CostSheetPersistenceMapper::toDomain)
                .collect(Collectors.toMap(CostSheet::sku, Function.identity(), (a, b) -> a));
    }

    /** null: every customer; else the customers whose requests {@code user} may read (possibly none). */
    private Set<UUID> reachableCustomers(CurrentUser user) {
        if (user.can(OrderPermissions.COST_SHEETS, Action.READ)) {
            return null;
        }
        SalesReach.Reach acting = reach.reachOf(user.userId(), null);
        return acting.everyCustomer() ? null : acting.actingFor();
    }

    private static Specification<CostRequestJpaEntity> overdue(Boolean overdue, Instant now) {
        if (overdue == null) {
            return Specs.all();
        }
        return (root, query, cb) -> cb.and(cb.equal(root.get("status"), CostRequest.Status.OPEN.name()),
                overdue ? cb.lessThanOrEqualTo(root.get("dueAt"), now) : cb.greaterThan(root.get("dueAt"), now));
    }

    /** The views of {@code rows}, in their order: sources, sheets in force, customers and people read once for all. */
    private List<RequestView> views(List<CostRequestJpaEntity> rows) {
        Instant now = clock.instant();
        LocalDate today = BusinessCalendar.date(now);
        List<CostRequestSourceJpaEntity> all = sources.findOfRequests(rows.stream().map(CostRequestJpaEntity::getId)
                .toList());
        Set<String> openSkus = rows.stream().filter(r -> CostRequest.Status.OPEN.name().equals(r.getStatus()))
                .map(CostRequestJpaEntity::getSku).collect(Collectors.toSet());
        Map<String, CostSheet> inForce = sheetsInForce(openSkus);
        Map<UUID, String> customerNames = customers.fullNames(rows.stream().map(CostRequestJpaEntity::getCustomerId)
                .collect(Collectors.toSet()));
        Set<UUID> people = new HashSet<>();
        all.stream().map(CostRequestSourceJpaEntity::getRequestedBy).filter(Objects::nonNull).forEach(people::add);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        Map<UUID, List<CostRequestSourceJpaEntity>> byRequest = new LinkedHashMap<>();
        all.forEach(s -> byRequest.computeIfAbsent(s.getCostRequestId(), k -> new ArrayList<>()).add(s));

        List<RequestView> views = new ArrayList<>(rows.size());
        for (CostRequestJpaEntity row : rows) {
            CostRequest request = CostRequestPersistenceMapper.toDomain(row, byRequest.getOrDefault(row.getId(),
                    List.of()));
            boolean open = request.status() == CostRequest.Status.OPEN;
            List<Integer> missing = open
                    ? request.missingCartons(Optional.ofNullable(inForce.get(request.sku().sku())), today)
                    : List.of();
            List<SourceView> sourceViews = request.sources().stream()
                    .map(s -> new SourceView(s.id(), s.kind(), s.quoteRequestId(), s.quoteId(), s.cartons(),
                            s.requestedBy(), s.requestedBy() == null ? null : names.get(s.requestedBy()),
                            s.requestedAt(), s.withdrawnAt()))
                    .toList();
            RevisionOfView revisionOf = request.revisionOf() == null ? null
                    : new RevisionOfView(request.revisionOf().customerSkuId(), request.revisionOf().sku());
            List<Integer> cartons = open || request.status() == CostRequest.Status.FULFILLED
                    ? List.copyOf(request.cartons()) : askedEver(request);
            views.add(new RequestView(request.id(), request.sku().sku(), request.sku().customerSkuId(),
                    request.sku().customerId(), customerNames.get(request.sku().customerId()), cartons, missing,
                    revisionOf, sourceViews, request.openedAt(), request.dueAt(), request.overdue(now),
                    request.status(), request.fulfilledAt(), request.cancelledAt(), request.cancelKind(),
                    request.cancelReason(), row.getVersion()));
        }
        return views;
    }

    /** Every carton count any source asked: what a cancelled request (all its sources withdrawn) asked for. */
    private static List<Integer> askedEver(CostRequest request) {
        SortedSet<Integer> all = new TreeSet<>();
        request.sources().forEach(s -> all.addAll(s.cartons()));
        return List.copyOf(all);
    }
}
