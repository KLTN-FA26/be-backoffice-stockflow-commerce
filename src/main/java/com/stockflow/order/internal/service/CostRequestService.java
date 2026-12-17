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
import com.stockflow.order.internal.domain.QuoteFloorCheck;
import com.stockflow.order.internal.domain.QuoteLine;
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
import java.util.function.BiFunction;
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
 * quote closes it too (SOAT-THIET-KE #2), so its sources then name the quote drawn from it and stay - asking only what
 * that quote still carries. A quote is followed too ({@link #followQuote}): every source naming it keeps only the
 * counts it carries and is withdrawn once the quote no longer needs the SKU - edited out, cancelled, expired or
 * converted (SOAT-CODE-3 #2). A request closed with no quote withdraws them. A request left with no live source is
 * cancelled; one whose cartons the sheet in force prices is fulfilled; a fulfilled one stays fulfilled.</p>
 *
 * <p>Three rules keep a quote request's ask honest (SOAT-CODE-3 #1, #3, #4): a quote request whose source was withdrawn
 * asks again with a new one, so what a request must price is always the union of its live sources; a BLOCKED SKU's
 * sources are left as they are (it may be sold again) and an OBSOLETE SKU's request is cancelled {@code SKU_RETIRED};
 * and a request Sales cancelled, saying why, is not opened again for the same quote request until the customer asks
 * other cartons of the SKU.</p>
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
     * {@link #followQuote} - so a source naming a quote is never written after its end was followed.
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

    /**
     * What a cost sheet just saved did to its SKU's open request: the requests it fulfilled (none or one), and the carton
     * counts that request still waits for when the sheet leaves some out (empty: nothing of the SKU waits any more).
     */
    public record Fulfilment(List<UUID> fulfilled, List<Integer> stillMissing) {

        public Fulfilment {
            fulfilled = List.copyOf(fulfilled);
            stillMissing = List.copyOf(stillMissing);
        }

        static final Fulfilment NOTHING_OPEN = new Fulfilment(List.of(), List.of());
    }

    /** The statuses of a quote that still needs its SKUs priced: anything but cancelled, expired or converted. */
    private static final Set<QuoteStatus> NEEDS_PRICING = Set.of(QuoteStatus.DRAFT, QuoteStatus.SENT,
            QuoteStatus.CHANGES_REQUESTED, QuoteStatus.ACCEPTED);

    private static final String ACTIVE = "ACTIVE";
    private static final String BLOCKED = "BLOCKED";
    private static final String OBSOLETE = "OBSOLETE";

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
     * The quote {@code quoteId} as it is now (THIET-KE c.8; SOAT-CODE-3 #2): every live source naming it - the quote
     * request's it was drawn from, Sales' asks from it, a requote's - keeps only the carton counts of its SKU the quote
     * still carries, and is withdrawn when it carries none: the SKU or the count edited out of the draft, or the quote
     * cancelled, expired or converted into its order. A request left with no source is cancelled
     * ({@code REQUEST_CLOSED}); a fulfilled one is not touched. Read as it is now whatever told of it, so a repeated or
     * late delivery converges.
     */
    @Transactional
    public void followQuote(UUID quoteId) {
        sheets.lockKey(QUOTE_LOCK + Objects.requireNonNull(quoteId, "quoteId"));
        List<UUID> ids = sources.requestsLiveForQuote(quoteId);
        if (ids.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Map<String, SortedSet<Integer>> carried = quotes.findById(quoteId).filter(q -> needsPricing(q, now))
                .map(CostRequestService::carried).orElse(Map.of());
        List<String> skus = requests.skusOf(ids);
        lockSkus(new TreeSet<>(skus));
        Map<String, CostSheet> inForce = sheetsInForce(skus);
        for (Loaded loaded : load(requests.findOpenForUpdate(ids))) {
            String sku = loaded.request.sku().sku();
            if (loaded.request.followQuote(quoteId, carried.getOrDefault(sku, new TreeSet<>()), now)) {
                settle(loaded.request, inForce.get(sku), now);
                save(loaded);
            }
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
     * Both told to {@code CostSheetPublished}: the ids answered (none or one), and the counts still awaited, so Sales
     * are not told a quote can be sent while a count of it still waits (SOAT-CODE-3 #7).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Fulfilment fulfilWith(CostSheet sheet, Instant at) {
        lockSkus(new TreeSet<>(List.of(sheet.sku())));
        Optional<CostRequestJpaEntity> open = requests.findOpenForUpdate(sheet.customerSkuId());
        if (open.isEmpty()) {
            return Fulfilment.NOTHING_OPEN;
        }
        Loaded loaded = load(List.of(open.get())).get(0);
        LocalDate day = BusinessCalendar.date(at);
        if (!loaded.request.coveredBy(Optional.of(sheet), day)) {
            return new Fulfilment(List.of(), loaded.request.missingCartons(Optional.of(sheet), day));
        }
        loaded.request.fulfil(sheet, day, at);
        save(loaded);
        return new Fulfilment(List.of(loaded.request.id()), List.of());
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
        return asked(user, command, (cartons, now) -> CostRequest.Source.salesAsk(Identifiers.newId(),
                command.quoteId(), cartons, user.userId(), now));
    }

    /**
     * A quote drawn up again ({@code RequoteService}, B3.1; THIET-KE c.8) needs a cost of a SKU for some carton counts:
     * the same as {@link #ask}, in the requote's transaction, but recorded as the requote's own source ({@code REQUOTE},
     * naming the new draft and the Sales user who drew it up), so the queue says why it is asked. Like every source
     * naming a quote, {@link #followQuote} withdraws it when the draft stops carrying the count or is cancelled, expired
     * or converted.
     *
     * @throws BusinessException as {@link #ask}; {@code quoteId} is required
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "cost-request", resourceId = "#result?.id()")
    public RequestView askForRequote(CurrentUser user, AskCommand command) {
        UUID quoteId = Objects.requireNonNull(command.quoteId(), "quoteId");
        return asked(user, command, (cartons, now) -> CostRequest.Source.requote(Identifiers.newId(), quoteId,
                cartons, user.userId(), now));
    }

    private RequestView asked(CurrentUser user, AskCommand command,
                              BiFunction<List<Integer>, Instant, CostRequest.Source> source) {
        String code = command.sku() == null ? "" : command.sku().strip();
        CustomerSku sku = customerSkus.find(code).orElseThrow(() -> new BusinessException(
                ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + code + " not found"));
        ownership.requireMayActFor(user, sku.ownerCustomerId());
        if (!ACTIVE.equals(sku.status())) {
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
        CostRequest.Source ask = source.apply(cartons, now);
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
        // Whose and which SKU, read as plain values: an entity read here would be the one the lock below hands back,
        // unrefreshed, and a fulfilment committed in between would surface as an optimistic-lock failure instead of
        // COST_REQUEST_NOT_OPEN (SOAT-CODE-3 #12).
        CostRequestJpaRepository.Head head = requests.headOf(id).orElseThrow(
                () -> new NotFoundException("cost-request", id));
        ownership.requireMayActFor(user, head.getCustomerId());
        lockSkus(new TreeSet<>(List.of(head.getSku())));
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

    /**
     * What a quote request asks now: the cartons of each SKU (once closed with a quote, only those the quote still
     * carries), the quote that answers it, whose it is.
     */
    private record Plan(UUID quoteRequestId, UUID customerId, Map<String, SortedSet<Integer>> wanted, UUID drawnQuoteId,
                        List<UUID> liveRequestIds) {
    }

    private void follow(Collection<UUID> quoteRequestIds) {
        if (quoteRequestIds.isEmpty()) {
            return;
        }
        List<UUID> ordered = quoteRequestIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
        ordered.forEach(id -> sheets.lockKey(QUOTE_REQUEST_LOCK + id));
        Instant now = clock.instant();
        List<Plan> plans = ordered.stream().map(id -> plan(id, now)).toList();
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
        plans.forEach(plan -> apply(plan, inForce, known, now));
    }

    private Plan plan(UUID quoteRequestId, Instant now) {
        Optional<QuoteRequests.ProjectRequest> found = quoteRequests.projectRequest(quoteRequestId);
        List<UUID> live = sources.requestsLiveForQuoteRequest(quoteRequestId);
        if (found.isEmpty()) {
            return new Plan(quoteRequestId, null, Map.of(), null, live);
        }
        QuoteRequests.ProjectRequest request = found.get();
        boolean open = "OPEN".equals(request.status());
        Quote drawn = open ? null : answeringQuote(request, now).orElse(null);
        Map<String, SortedSet<Integer>> carried = drawn == null ? null : carried(drawn);
        Map<String, SortedSet<Integer>> wanted = new TreeMap<>();
        if (open || drawn != null) {
            for (QuoteRequests.ProjectLine line : request.lines()) {
                if (line.approved() && line.customerSku() != null && line.cartons() >= 1) {
                    wanted.computeIfAbsent(line.customerSku(), k -> new TreeSet<>()).add(line.cartons());
                }
            }
        }
        if (carried != null) {
            // Drawn: the quote replaced the request - a count Sales took off it is asked by nobody any more.
            wanted.forEach((sku, counts) -> counts.retainAll(carried.getOrDefault(sku, new TreeSet<>())));
            wanted.values().removeIf(Set::isEmpty);
        }
        return new Plan(quoteRequestId, request.customerId(), wanted, drawn == null ? null : drawn.id(), live);
    }

    /**
     * The quote that answered a closed request and still needs its SKUs priced: the one merged into (a merge ask), else
     * the one drawn from it - not cancelled, expired or converted. Empty: it closed without a quote (Sales closed it,
     * the customer emptied it, the merge was declined), or the quote's need is over.
     */
    private Optional<Quote> answeringQuote(QuoteRequests.ProjectRequest request, Instant now) {
        Optional<UUID> answered = request.merge() != null && "ABSORBED".equals(request.merge().state())
                ? Optional.ofNullable(request.merge().mergedIntoQuoteId())
                : quotes.findByRequestId(QuotesFromRequests.requestKeyOf(QuotesFromRequests.Scope.PROJECT,
                        request.id())).map(Quote::id);
        if (answered.isEmpty()) {
            return Optional.empty();
        }
        // Its status read under the quote's lock: an end committed before is seen, one followed after sees the sources
        // written here.
        sheets.lockKey(QUOTE_LOCK + answered.get());
        return quotes.findById(answered.get()).filter(q -> needsPricing(q, now));
    }

    private void apply(Plan plan, Map<String, CostSheet> inForce, Map<String, CustomerSku> known, Instant now) {
        LocalDate today = BusinessCalendar.date(now);
        Map<UUID, Loaded> bySku = new HashMap<>();
        if (!plan.liveRequestIds().isEmpty()) {
            for (Loaded loaded : load(requests.findOpenForUpdate(plan.liveRequestIds()))) {
                bySku.put(loaded.request.sku().customerSkuId(), loaded);
            }
        }
        // The requests it is a live source of: a BLOCKED SKU's are left as they are (it may be sold again); an OBSOLETE
        // SKU's is cancelled as retired, whoever followed first; a SKU no longer asked (its design left the request,
        // the request closed with no quote, the quote no longer carries it) has the source withdrawn.
        for (Loaded loaded : bySku.values()) {
            CustomerSku sku = known.get(loaded.request.sku().sku());
            if (sku != null && BLOCKED.equals(sku.status())) {
                continue;
            }
            if (sku != null && OBSOLETE.equals(sku.status())) {
                loaded.request.cancel(CostRequest.CancelKind.SKU_RETIRED, null, now);
                save(loaded);
                continue;
            }
            if (!wanted(plan, known, loaded.request.sku().sku())) {
                loaded.request.withdrawWhere(s -> plan.quoteRequestId().equals(s.quoteRequestId()), now);
                settle(loaded.request, inForce.get(loaded.request.sku().sku()), now);
                save(loaded);
            }
        }
        Map<UUID, SortedSet<Integer>> droppedBySales = null;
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
            if (loaded != null && loaded.request.liveSourceOfQuoteRequest(plan.quoteRequestId()).isPresent()) {
                loaded.request.followQuoteRequest(plan.quoteRequestId(), asked.getValue(), plan.drawnQuoteId());
                settle(loaded.request, sheet.orElse(null), now);
                save(loaded);
                continue;
            }
            if (CostRequest.missing(asked.getValue(), sheet, today).isEmpty()) {
                continue;
            }
            if (droppedBySales == null) {
                droppedBySales = droppedBySales(plan.quoteRequestId());
            }
            if (asked.getValue().equals(droppedBySales.get(sku.id()))) {
                // Sales cancelled this ask, saying why (the customer dropped the SKU): it stands until the customer
                // asks other cartons of it.
                continue;
            }
            CostRequest.Source source = CostRequest.Source.quoteRequest(Identifiers.newId(), plan.quoteRequestId(),
                    plan.drawnQuoteId(), asked.getValue(), now);
            if (loaded != null) {
                // A new source: none of this quote request is live on the request (never was, or withdrawn).
                loaded.request.add(source);
                settle(loaded.request, sheet.orElse(null), now);
                save(loaded);
            } else {
                Loaded opened = opened(sku, source, now);
                save(opened);
                announceIfOpened(opened);
            }
        }
    }

    /**
     * The SKUs whose latest request asked by the quote request {@code quoteRequestId} Sales cancelled with a reason, each
     * with the cartons that source asked. One statement, no entity read (the requests are locked later).
     */
    private Map<UUID, SortedSet<Integer>> droppedBySales(UUID quoteRequestId) {
        Map<UUID, SortedSet<Integer>> dropped = new HashMap<>();
        Set<UUID> seen = new HashSet<>();
        for (CostRequestSourceJpaRepository.Asked asked : sources.askedByQuoteRequest(quoteRequestId)) {
            if (!seen.add(asked.customerSkuId())) {
                continue;
            }
            if (CostRequest.CancelKind.BY_SALES.name().equals(asked.cancelKind())) {
                dropped.put(asked.customerSkuId(), new TreeSet<>(asked.cartons()));
            }
        }
        return dropped;
    }

    /** Whether the plan still asks for {@code sku}: on it, an ACTIVE SKU of the request's own customer. */
    private static boolean wanted(Plan plan, Map<String, CustomerSku> known, String sku) {
        CustomerSku found = known.get(sku);
        return plan.wanted().containsKey(sku) && found != null && ACTIVE.equals(found.status())
                && found.ownerCustomerId().equals(plan.customerId());
    }

    /** Whether {@code quote} still needs its SKUs priced, as its status reads at {@code now}. */
    private static boolean needsPricing(Quote quote, Instant now) {
        return NEEDS_PRICING.contains(quote.statusAt(now));
    }

    /**
     * The carton counts {@code quote} carries per SKU: every break of a line measured against its cost (the line's own
     * cartons when it has no break yet) - exactly what sending it prices (QuoteFloorCheck).
     */
    static Map<String, SortedSet<Integer>> carried(Quote quote) {
        Map<String, SortedSet<Integer>> carried = new TreeMap<>();
        for (QuoteLine line : quote.offer().lines()) {
            if (!QuoteFloorCheck.measured(line) || line.sku() == null) {
                continue;
            }
            SortedSet<Integer> counts = carried.computeIfAbsent(line.sku().code(), k -> new TreeSet<>());
            if (line.tiers().isEmpty()) {
                counts.add(line.quantity());
            } else {
                line.tiers().forEach(tier -> counts.add(tier.minQuantity()));
            }
            counts.removeIf(c -> c < 1);
        }
        return carried;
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
     * A new request for {@code sku}, due {@code cost_request_due_hours} of the policy's working hours on - eight of them
     * one working day of {@code BusinessHours.standard()} ({@link CostRequest#dueAt}) - marked "revision of" the SKU its
     * design revises.
     */
    private Loaded opened(CustomerSku sku, CostRequest.Source first, Instant now) {
        CostRequest.RevisionOf revisionOf = revisions.parentOf(sku)
                .map(parent -> new CostRequest.RevisionOf(parent.id(), parent.sku())).orElse(null);
        Instant due = CostRequest.dueAt(BusinessHours.standard(), now, policies.company().costRequestDueHours());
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
