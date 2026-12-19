package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.i18n.Label;
import com.stockflow.common.persistence.Pages;
import com.stockflow.contracts.DesignProjectQuoteRequestClosed;
import com.stockflow.contracts.DesignProjectQuoteRequestReady;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesiredDelivery;
import com.stockflow.design.internal.domain.DesignProjectRules;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignStatusSince;
import com.stockflow.design.internal.domain.ProjectEventType;
import com.stockflow.design.internal.domain.QuoteRequestRules;
import com.stockflow.design.internal.domain.QuoteRequestStatus;
import com.stockflow.design.internal.domain.WhenAsked;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestLineJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectQuoteRequestJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectQuoteRequestLineJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewWaitJpaRepository;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import com.stockflow.design.spi.ProjectDeals;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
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
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One quote asked over designs of a design project (kltn-docs 12 §4.11; BR-21, BR-25; 16 §4.2): a line per design, the
 * cartons of each a suggestion (14 BR-22), one delivery date for all of it. Not an order, no stock held, no price
 * (BR-15).
 *
 * <p><b>Asked before every design is approved</b> (BR-25, 2026-11-25): a line names a design waiting for review, one
 * returned for changes, or an approved one - asked with a batch submission ({@link #openFromBatch}) or on its own. The
 * sales staff draw the quote only once every line is approved (from its COSTED pricing request, {@code QuoteFromPricingRequestService}, under the request's
 * lock); the approval of the last one tells them so ({@link DesignProjectQuoteRequestReady}). A line that hangs - a
 * returned design never fixed - the customer drops (asking again without it; an empty ask closes the request), or a
 * salesperson closes the request with a reason ({@link #closeByStaff}). A deleted design leaves the request by itself
 * ({@link #dropDeleted}).</p>
 *
 * <p>The sales staff are told ({@link DesignProjectQuoteRequested}) and list the requests with the project's name as
 * context (BR-17); the chat carries the request as a card of several lines.</p>
 *
 * <p><b>The project's request is the only quote request</b> (owner decision 2026-12-01: a single design's request is
 * gone). Every way into it <em>adds</em> lines to the project's open request, or opens one when none is open - the
 * button on the project, the button on one design ({@link #addLines}) and a batch submitted with a quote
 * ({@link #openFromBatch}); a design already on it takes the cartons asked now, the others stay. Only the customer
 * editing the request - dropping a line, changing cartons - replaces every line ({@link #request}), and that edit names
 * the {@code version} it read, so that a line another tab or a submission added meanwhile is not dropped unseen.</p>
 *
 * <p><b>One open request per project and delivery address</b> (B40; flow audit 2026-12-03 §3, decision 9.2): each
 * request names the customer's SHIPPING address its goods go to - the one asked for, else the customer's default one,
 * else none - and two sites of one project are two requests, two quotes, each with its own freight. The customer who
 * clicks "ask for a quote" twice - a double click, a retried request, a second tab - gets the request already open for
 * that address, and the sales staff are told once.
 * Asking something else while it is open changes what it asks, and they are told what it asks now. Once it is closed,
 * the project asks anew; a request a quote answered takes no change ({@code QUOTE_REQUEST_ALREADY_QUOTED}). A change
 * of its lines moves its version even when its own row is unchanged.</p>
 *
 * <p><b>Asking again never overwrites unseen</b> (flow audit 2026-12-03 §3.2): adding a design already on the open
 * request of the same address at other cartons, or one a quote of the project in progress names, is refused with
 * {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} until the customer chooses ({@link WhenAsked}); a design on a signed
 * contract is a reorder and asks freely. Only the customer's edit of every line ({@link #request}) replaces cartons
 * without asking: they are editing that very request.</p>
 *
 * <p><b>A closed project</b> asks a quote too, over approved designs only ({@link DesignProjectRules#requireQuotable}):
 * reordering a printed design of a closed project goes through it.</p>
 *
 * <p><b>Locks, always in this order:</b> the project, then the designs (id order: the customer's ask locks every design
 * the request will name in one run; a submission's are locked by the submission first, then the request's other
 * designs, each run in id order), then the request. The
 * customer changes a request, and a salesperson closes it or draws its quote, under the project's lock; a design
 * approved or deleted reaches its request from the design's own lock (design, then request) and writes no project
 * history - a project event's foreign key would wait on the project a customer's ask holds while that ask waits on the
 * design; a design on the requests of two addresses reaches them in id order. Inserting a line takes a key-share lock
 * on its design, which is why the customer's ask locks its designs before the request.
 * {@code uk_design_project_quote_request_open_address} is the last line of defence. What the order module has quoted
 * ({@link ProjectDeals}) is read without a lock: it only decides whether the customer must choose.</p>
 */
@Service
@Transactional
public class DesignProjectQuoteRequestService {

    /** The longest reason a salesperson gives for closing a request without a quote (the column's own length). */
    public static final int MAX_CLOSE_REASON = 1000;

    private final DesignProjectService projectService;
    private final DesignProjectJpaRepository projects;
    private final DesignDraftJpaRepository drafts;
    private final DesignSnapshotJpaRepository snapshots;
    private final DesignProjectQuoteRequestJpaRepository requests;
    private final DesignProjectQuoteRequestLineJpaRepository lines;
    private final DesignDecisionJpaRepository decisions;
    private final CustomerSkus customerSkus;
    private final CustomerService customers;
    private final RequestOutcomes outcomes;
    private final ApplicationEventPublisher events;
    private final EntityManager entityManager;
    private final Clock clock;
    private final ObjectProvider<ProjectDeals> deals;
    private final DesignReviewWaitJpaRepository waits;

    @SuppressWarnings("java:S107")
    public DesignProjectQuoteRequestService(DesignProjectService projectService, DesignProjectJpaRepository projects,
                                            DesignDraftJpaRepository drafts, DesignSnapshotJpaRepository snapshots,
                                            DesignProjectQuoteRequestJpaRepository requests,
                                            DesignProjectQuoteRequestLineJpaRepository lines,
                                            DesignDecisionJpaRepository decisions, CustomerSkus customerSkus,
                                            CustomerService customers, RequestOutcomes outcomes,
                                            ApplicationEventPublisher events, EntityManager entityManager,
                                            Clock clock, ObjectProvider<ProjectDeals> deals,
                                            DesignReviewWaitJpaRepository waits) {
        this.projectService = projectService;
        this.projects = projects;
        this.drafts = drafts;
        this.snapshots = snapshots;
        this.requests = requests;
        this.lines = lines;
        this.decisions = decisions;
        this.customerSkus = customerSkus;
        this.customers = customers;
        this.outcomes = outcomes;
        this.events = events;
        this.entityManager = entityManager;
        this.clock = clock;
        this.deals = deals;
        this.waits = waits;
    }

    /**
     * One design asked, its cartons and - when it is already asked or quoted - what the customer wants
     * ({@code whenAlreadyAsked}, flow audit 2026-12-03 §3.2); null until they are asked to choose.
     */
    public record LineInput(UUID designId, int cartons, WhenAsked whenAlreadyAsked) {

        /** A line asking with no choice made. */
        public LineInput(UUID designId, int cartons) {
            this(designId, cartons, null);
        }
    }

    /**
     * Where else a design is asked or quoted (flow audit 2026-12-03 §3.2, §3.4).
     *
     * @param where     {@code REQUEST} (an open request, {@code requestId}), {@code MERGE_ASK} (a merge ask still
     *                  waiting for Sales, {@code requestId}; {@code quoteId} the quote it asks into),
     *                  {@code QUOTE} (a quote in progress),
     *                  {@code SUPPLEMENT} (an order made from a quote whose contract nobody signed yet: what it would
     *                  take is a supplement quote) or {@code SIGNED_CONTRACT} (a signed contract: asking again is a
     *                  reorder)
     * @param number    the quote's number, or the order's once there is one; null for a quote never sent - Sales'
     *                  working copy, which the customer was not shown - and for a request
     * @param cartons   the cartons of the design there
     * @param quoteId   the quote: for {@code SUPPLEMENT} the order's open supplementary quote, null while it has none
     *                  (the quote the design would land in), else the quote itself
     * @param baseQuoteId for {@code SUPPLEMENT}, the quote the order was placed from - the one a merge ask names and
     *                  versions; null otherwise
     */
    public record AlreadyOn(String where, UUID requestId, UUID quoteId, String number, int cartons, UUID baseQuoteId) {

        /** Where with no base quote: a request or a quote of its own. */
        public AlreadyOn(String where, UUID requestId, UUID quoteId, String number, int cartons) {
            this(where, requestId, quoteId, number, cartons, null);
        }
    }

    /**
     * One line as read: the design as it is now, its own SKU once approved, the cartons asked, - for a design returned
     * for changes - why, so the customer knows what to fix or drop (BR-25), and where else it is quoted
     * ({@code alreadyOn}: "reorder of contract ..." for Sales).
     */
    public record LineView(UUID designId, String designName, DesignStatus designStatus, String customerSku,
                           int cartons, String returnReason, List<AlreadyOn> alreadyOn, Instant statusSince) {

        /** A line read without the time of its status ({@code QuoteRequests.ProjectLine#statusSince}). */
        public LineView(UUID designId, String designName, DesignStatus designStatus, String customerSku, int cartons,
                        String returnReason, List<AlreadyOn> alreadyOn) {
            this(designId, designName, designStatus, customerSku, cartons, returnReason, alreadyOn, null);
        }

        /** A line quoted nowhere else. */
        public LineView(UUID designId, String designName, DesignStatus designStatus, String customerSku, int cartons,
                        String returnReason) {
            this(designId, designName, designStatus, customerSku, cartons, returnReason, List.of());
        }
    }

    /**
     * A project quote request as read; {@code projectName} is the context the sales staff see (BR-17);
     * {@code closeReason} is why a salesperson closed it without a quote (BR-25.3); {@code version}, what an edit of
     * every line names ({@link #request(UUID, UUID, List, LocalDate, UUID, Long, UUID)}); {@code deliveryAddressId}
     * and its one-line {@code deliveryAddressLabel}, read from the book now: null when none was asked for, or the
     * customer deleted it since.
     */
    public record ProjectQuoteRequestView(UUID id, UUID projectId, String projectName, UUID customerId,
                                          String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                          Instant requestedAt, QuoteRequestStatus status, Instant closedAt,
                                          UUID closedBy, String closeReason, List<LineView> lines, long version,
                                          UUID deliveryAddressId, String deliveryAddressLabel, MergeView merge,
                                          List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount) {

        public ProjectQuoteRequestView {
            desiredDeliveryDates = desiredDeliveryDates == null ? List.of() : List.copyOf(desiredDeliveryDates);
        }

        /** With no batch count asked (HOP-DONG-API §10). */
        public ProjectQuoteRequestView(UUID id, UUID projectId, String projectName, UUID customerId,
                                       String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                       Instant requestedAt, QuoteRequestStatus status, Instant closedAt,
                                       UUID closedBy, String closeReason, List<LineView> lines, long version,
                                       UUID deliveryAddressId, String deliveryAddressLabel, MergeView merge,
                                       List<LocalDate> desiredDeliveryDates) {
            this(id, projectId, projectName, customerId, customerName, desiredDeliveryDate, requestedBy, requestedAt,
                    status, closedAt, closedBy, closeReason, lines, version, deliveryAddressId, deliveryAddressLabel,
                    merge, desiredDeliveryDates, null);
        }

        /** With no delivery dates suggested (plan 2 of 2026-12-04, section C). */
        public ProjectQuoteRequestView(UUID id, UUID projectId, String projectName, UUID customerId,
                                       String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                       Instant requestedAt, QuoteRequestStatus status, Instant closedAt,
                                       UUID closedBy, String closeReason, List<LineView> lines, long version,
                                       UUID deliveryAddressId, String deliveryAddressLabel, MergeView merge) {
            this(id, projectId, projectName, customerId, customerName, desiredDeliveryDate, requestedBy, requestedAt,
                    status, closedAt, closedBy, closeReason, lines, version, deliveryAddressId, deliveryAddressLabel,
                    merge, List.of());
        }

        /** An ordinary request (no merge ask). */
        public ProjectQuoteRequestView(UUID id, UUID projectId, String projectName, UUID customerId,
                                       String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                       Instant requestedAt, QuoteRequestStatus status, Instant closedAt,
                                       UUID closedBy, String closeReason, List<LineView> lines, long version,
                                       UUID deliveryAddressId, String deliveryAddressLabel) {
            this(id, projectId, projectName, customerId, customerName, desiredDeliveryDate, requestedBy, requestedAt,
                    status, closedAt, closedBy, closeReason, lines, version, deliveryAddressId, deliveryAddressLabel,
                    null);
        }

        /** A request asked with no delivery address. */
        public ProjectQuoteRequestView(UUID id, UUID projectId, String projectName, UUID customerId,
                                       String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                       Instant requestedAt, QuoteRequestStatus status, Instant closedAt,
                                       UUID closedBy, String closeReason, List<LineView> lines, long version) {
            this(id, projectId, projectName, customerId, customerName, desiredDeliveryDate, requestedBy, requestedAt,
                    status, closedAt, closedBy, closeReason, lines, version, null, null);
        }

        /** How many of its lines are approved: the chat card's "approved x/y". */
        public int approvedCount() {
            return (int) lines.stream().filter(l -> l.designStatus() == DesignStatus.APPROVED).count();
        }
    }

    /**
     * A merge ask (flow audit 2026-12-03 §4): the quote it names, where it stands ({@code PENDING}, {@code ABSORBED},
     * {@code DECLINED}, {@code WITHDRAWN}), the quote that took it, why it was declined. A quote's number is null for
     * the customer until that quote was sent; each line's {@code onExisting} is on {@link #lines}.
     */
    public record MergeView(UUID quoteId, String quoteNumber, boolean quoteSent, String state,
                            UUID mergedIntoQuoteId, String mergedIntoQuoteNumber, boolean mergedIntoSent,
                            String declineReason, Instant decidedAt, Map<UUID, String> onExisting) {
    }

    /** A request as asked: {@code created} when it is new, false when the open one answers (or now asks this). */
    public record Asked(ProjectQuoteRequestView request, boolean created) {
    }

    /** A request locked after its project, both read as they are now. */
    record LockedRequest(DesignProjectJpaEntity project, DesignProjectQuoteRequestJpaEntity request) {
    }

    /**
     * The delivery address a request is asked for (flow audit 2026-12-03 §3.2): {@code id} null when the customer has
     * none; {@code key}, the request's unique key with its project - the address, the zero UUID with none, or the key
     * of the request named, whose address the customer may have deleted since.
     */
    public record DeliveryAddress(UUID id, String label, UUID key) {

        DeliveryAddress(UUID id, String label) {
            this(id, label, DesignProjectQuoteRequestJpaEntity.keyOf(id));
        }
    }

    /** As {@link #request(UUID, UUID, List, LocalDate, UUID, Long, UUID)}, naming no request, version or address. */
    public Asked request(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate) {
        return request(projectId, actor, asked, desiredDeliveryDate, null, null, null);
    }

    /** As {@link #request(UUID, UUID, List, LocalDate, UUID, Long, UUID)}, naming no address. */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked request(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                         UUID requestId, Long version) {
        return request(projectId, actor, asked, desiredDeliveryDate, requestId, version, null);
    }

    /**
     * The project's owner edits what the project's request asks - every line at once - or asks one quote over
     * {@code asked}: each a design of the project named once, waiting for review, returned for changes or approved,
     * with 1 to {@value QuoteRequestRules#MAX_CARTONS} cartons; one delivery date, today or later. With a request of the
     * project open, the same ask answers with it and changes nothing - no history, no notice - and a different one
     * changes what it asks: a line left out is dropped (BR-25.4). An empty ask closes the open request, by nobody. To
     * add designs without restating the others, {@link #addLines}.
     *
     * <p>A closed project's request names approved designs only ({@link DesignProjectRules#requireQuotable}).</p>
     *
     * @param requestId the request the customer is changing, as they read it; null for the project's open one. Named,
     *                  it must still be open: a request a quote answered is not changed, and no other one is opened in
     *                  its place behind the customer's back
     * @param version   the request's version as the customer read it; null skips the check (a client that does not
     *                  send it yet). Given, it goes with {@code requestId} - versions count per request, and a request
     *                  opened since starts at 0 again, so a bare number could match another request - and must be that
     *                  request's version now: a line another tab or a submission added meanwhile would otherwise be
     *                  dropped unseen
     * @param deliveryAddressId the address the request is for (flow audit 2026-12-03 §3.2): with {@code requestId}, null
     *                  or that request's own - a request keeps the address it was asked for; without, null for the
     *                  customer's default SHIPPING address (none when they have none), and the open request of that
     *                  address is the one edited
     * @throws BusinessException 400 for no line and no request open, a design named twice, cartons out of range, a
     *         past date, a {@code version} without {@code requestId}, {@code QUOTE_REQUEST_ADDRESS_INVALID} on
     *         {@code deliveryAddressId} for an address not a SHIPPING one of the customer, or not the named request's; 409 {@code DESIGN_NOT_APPROVED} (with
     *         {@code details.designIds}) for a design that cannot be asked - a draft never reviewed, one deleted -,
     *         {@code QUOTE_REQUEST_ALREADY_QUOTED}, {@code DESIGN_QUOTE_REQUEST_CLOSED}, {@code CONFLICT} for a
     *         {@code version} the named request no longer has, {@code DESIGN_PROJECT_ARCHIVED} (with {@code details.designIds}) for a closed
     *         project and a design not approved, {@code CUSTOMER_NOT_ACTIVE}; 404 for a design or request not of the
     *         project, or anyone but the owner
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked request(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                         UUID requestId, Long version, UUID deliveryAddressId) {
        return request(projectId, actor, asked, desiredDeliveryDate, null, requestId, version, deliveryAddressId);
    }

    /**
     * {@link #request(UUID, UUID, List, LocalDate, UUID, Long, UUID)} with the delivery dates the customer suggests
     * when they want several deliveries (plan 2 of 2026-12-04, section C): checked and ordered by
     * {@link QuoteRequestRules#desiredDates}, the first of them the request's date. A suggestion for Sales only.
     *
     * @throws BusinessException as above; 400 on {@code desiredDeliveryDates[i]} for a date missing, past or twice, on
     *         {@code desiredDeliveryDates} for more than {@value QuoteRequestRules#MAX_DESIRED_DATES}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked request(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                         List<LocalDate> desiredDeliveryDates, UUID requestId, Long version,
                         UUID deliveryAddressId) {
        return request(projectId, actor, asked, desiredDeliveryDate, desiredDeliveryDates, null, requestId, version,
                deliveryAddressId);
    }

    /** {@link #request} with the number of deliveries the customer would like (HOP-DONG-API §10). */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked request(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                         List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount, UUID requestId,
                         Long version, UUID deliveryAddressId) {
        List<LineInput> wanted = asked == null ? List.of() : asked;
        if (version != null && requestId == null) {
            String message = "version names the version of a request: send the requestId it was read from";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new FieldError("requestId", message, "NotNull")));
        }
        Set<UUID> named = requireValidAsk(wanted, desiredDeliveryDate);
        DesiredDelivery wish = wish(desiredDeliveryDate, desiredDeliveryDates, desiredBatchCount, "");
        // Open or closed: what a closed project's request may name is checked once its designs are read under lock.
        DesignProjectJpaEntity project = projectService.lock(projectId, actor);
        DeliveryAddress address;
        if (requestId != null) {
            DesignProjectQuoteRequestJpaEntity edited = requests.findById(requestId)
                    .filter(r -> projectId.equals(r.getProjectId()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            requireOpenAsNamed(edited);
            if (deliveryAddressId != null && !deliveryAddressId.equals(edited.getDeliveryAddressId())) {
                throw addressInvalid("deliveryAddressId");
            }
            address = new DeliveryAddress(edited.getDeliveryAddressId(), null, edited.getAddressKey());
        } else {
            address = addressOf(project.getCustomerId(), deliveryAddressId, "deliveryAddressId");
        }
        if (wanted.isEmpty()) {
            return emptied(project, requestId, version, address.key());
        }
        requireActiveCustomer(actor, project);
        Map<UUID, DesignDraftJpaEntity> designs = lockDesigns(projectId, named, List.of());
        requireQuotable(project, designs.values());
        Map<UUID, String> skus = customerSkusOf(designs.values());

        Optional<DesignProjectQuoteRequestJpaEntity> open = lockOpen(projectId, address.key());
        if (requestId != null && open.map(r -> !r.getId().equals(requestId)).orElse(true)) {
            // Closed while the customer was asking: a quote answered it, or its last design was deleted.
            requireOpenAsNamed(lockFresh(requestId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));
        }
        requireVersion(open, version);
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        wanted.forEach(line -> cartons.put(line.designId(), line.cartons()));
        DesignProjectQuoteRequestJpaEntity request;
        String history;
        boolean wasReady = false;
        if (open.isPresent()) {
            request = open.get();
            List<DesignProjectQuoteRequestLineJpaEntity> before = lines.findByRequestIdIn(List.of(request.getId()));
            if (sameAsk(request, before, cartons, wish)) {
                // A second click on the same ask: the request it made, told to nobody again.
                return new Asked(views(List.of(request)).getFirst(), false);
            }
            wasReady = requests.unapprovedDesigns(request.getId()).isEmpty();
            // Deleted and flushed before the new lines go in: Hibernate would otherwise insert first and meet the key.
            lines.deleteAll(before);
            lines.flush();
            request.askAgain(wish);
            request = requests.saveAndFlush(request);
            history = "Request " + request.getId() + " asked again: ";
        } else {
            request = requests.saveAndFlush(new DesignProjectQuoteRequestJpaEntity(projectId, actor, wish,
                    address.id()));
            history = "Request " + request.getId() + ": ";
        }
        List<DesignProjectQuoteRequested.Line> facts = writeLines(request, cartons, designs, skus, actor,
                wish.date(), designs.keySet());
        if (open.isPresent()) {
            linesChanged(request);
        }
        projectService.record(project, actor, ProjectEventType.PROJECT_QUOTE_REQUESTED, history
                + wanted.stream().map(l -> l.designId() + " x" + l.cartons()).collect(Collectors.joining(", "))
                + deliveryHistory(wish));
        Instant now = clock.instant();
        events.publishEvent(requested(request.getId(), projectId, project.getCustomerId(), facts, wish, now));
        if (open.isPresent() && !wasReady) {
            // The customer dropped the last line still waiting: Sales can quote the rest now (BR-25.4).
            publishIfReady(request, project.getCustomerId(), now);
        }
        return new Asked(views(List.of(request)).getFirst(), open.isEmpty());
    }

    /**
     * The project's owner adds designs to the project's open request, or opens one over them when none is open - the
     * button on the project and the one on a single design alike (owner decision 2026-12-01, Q2): a design already on
     * it takes the cartons asked now, every other line stays; the date, when one is given, replaces the one asked, else
     * the request keeps its own. Asked as it already stands, it answers with the request and changes nothing - no
     * history, no notice. Each design is of the project, named once, waiting for review, returned for changes or
     * approved, with 1 to {@value QuoteRequestRules#MAX_CARTONS} cartons; the date today or later. A closed project
     * takes approved designs only, on every line of its request.
     *
     * <p>The request is the open one of the delivery address asked for, else of the customer's default SHIPPING address,
     * else of none (flow audit 2026-12-03 §3.2). A design asked again is resolved by its line's
     * {@link LineInput#whenAlreadyAsked}: see {@link #resolveAsked}.</p>
     *
     * <p>Locks as every other ask: the project, then every design the request will name - added and kept - in id order,
     * then the request.</p>
     *
     * @throws BusinessException 400 for no line, a design named twice, cartons out of range (ADD included), a past
     *         date, {@code QUOTE_REQUEST_ADDRESS_INVALID} on {@code deliveryAddressId}; 409
     *         {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} with {@code details.conflicts} and {@code fieldErrors} on
     *         {@code lines[i].whenAlreadyAsked}, {@code DESIGN_NOT_APPROVED} (with {@code details.designIds}) for a
     *         draft never reviewed or a deleted design, {@code DESIGN_PROJECT_ARCHIVED} (with {@code details.designIds})
     *         for a closed project and a design not approved, {@code CUSTOMER_NOT_ACTIVE}; 404 for a design not of the
     *         project, or anyone but the owner
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked addLines(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                          UUID deliveryAddressId) {
        return addLines(projectId, actor, asked, desiredDeliveryDate, null, deliveryAddressId);
    }

    /**
     * {@link #addLines(UUID, UUID, List, LocalDate, UUID)} with the delivery dates the customer suggests (plan 2 of
     * 2026-12-04, section C): given, they replace the request's date and dates, as a date given does.
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked addLines(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                          List<LocalDate> desiredDeliveryDates, UUID deliveryAddressId) {
        return addLines(projectId, actor, asked, desiredDeliveryDate, desiredDeliveryDates, null, deliveryAddressId);
    }

    /** {@link #addLines} with the number of deliveries the customer would like (HOP-DONG-API §10). */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public Asked addLines(UUID projectId, UUID actor, List<LineInput> asked, LocalDate desiredDeliveryDate,
                          List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount, UUID deliveryAddressId) {
        List<LineInput> wanted = asked == null ? List.of() : asked;
        if (wanted.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Add at least one design to the quote request")
                    .localized("refusal.design.projectNoLine");
        }
        Set<UUID> named = requireValidAsk(wanted, desiredDeliveryDate);
        DesiredDelivery wish = wish(desiredDeliveryDate, desiredDeliveryDates, desiredBatchCount, "");
        DesignProjectJpaEntity project = projectService.lock(projectId, actor);
        requireActiveCustomer(actor, project);
        DeliveryAddress address = addressOf(project.getCustomerId(), deliveryAddressId, "deliveryAddressId");
        // Under the project's lock its open request only loses lines meanwhile (a design deleted), never gains one: the
        // designs it keeps are locked with the ones added, all in id order, before the request.
        List<UUID> kept = requests.findOpen(projectId, address.key())
                .map(found -> lines.findByRequestIdIn(List.of(found.getId())).stream()
                        .map(DesignProjectQuoteRequestLineJpaEntity::getDraftId).toList()).orElse(List.of());
        Map<UUID, DesignDraftJpaEntity> designs = lockDesigns(projectId, named, kept);
        Merged merged = mergeLines(project, actor, wanted, wish, designs, true, address, "lines[");
        return new Asked(views(List.of(merged.request())).getFirst(), merged.created());
    }

    /**
     * What a batch submission asks with its designs (BR-25.1), checked before anything is read: each line a design of
     * the batch, named once, with 1 to {@value QuoteRequestRules#MAX_CARTONS} cartons; the date today or later. Every
     * fault is named at once, under {@code quoteRequest.}, as the client sent it.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} with {@code fieldErrors} on
     *         {@code quoteRequest.lines[i].designId}, {@code quoteRequest.lines[i].cartons},
     *         {@code quoteRequest.desiredDeliveryDate}
     */
    public void requireValidBatchAsk(List<LineInput> asked, LocalDate desiredDeliveryDate,
                                     List<LocalDate> desiredDeliveryDates, Collection<UUID> batch) {
        requireValidBatchAsk(asked, desiredDeliveryDate, desiredDeliveryDates, null, batch);
    }

    /** {@link #requireValidBatchAsk} with the number of deliveries asked, checked with the rest. */
    public void requireValidBatchAsk(List<LineInput> asked, LocalDate desiredDeliveryDate,
                                     List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount,
                                     Collection<UUID> batch) {
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<FieldError> faults = new ArrayList<>();
        if (asked == null || asked.isEmpty()) {
            faults.add(FieldError.localized("quoteRequest.lines", "A quote request names at least one design",
                    "Size", "refusal.design.projectNoLine"));
        } else {
            Set<UUID> named = new HashSet<>();
            for (int i = 0; i < asked.size(); i++) {
                LineInput line = asked.get(i);
                String field = "quoteRequest.lines[" + i + "].";
                if (line == null || line.designId() == null) {
                    faults.add(FieldError.localized(field + "designId", "designId is required", "NotNull",
                            "refusal.design.quoteLineNotInBatch"));
                    continue;
                }
                if (!batch.contains(line.designId())) {
                    faults.add(FieldError.localized(field + "designId", "This design is not in the batch",
                            "NotInBatch", "refusal.design.quoteLineNotInBatch"));
                } else if (!named.add(line.designId())) {
                    faults.add(FieldError.localized(field + "designId", "Each design is named once in a request",
                            "Duplicate", "refusal.design.projectDesignTwice"));
                }
                collect(faults, () -> QuoteRequestRules.requireValid(line.cartons(), null, today, field));
            }
        }
        collect(faults, () -> QuoteRequestRules.requireValid(1, desiredDeliveryDate, today, "quoteRequest."));
        collect(faults, () -> DesiredDelivery.asked(desiredDeliveryDate, desiredDeliveryDates, desiredBatchCount,
                today, "quoteRequest."));
        if (!faults.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, faults.size()
                    + " fault(s) in the quote request; nothing was submitted", faults);
        }
    }

    private static void collect(List<FieldError> faults, Runnable check) {
        try {
            check.run();
        } catch (BusinessException e) {
            faults.addAll(e.fieldErrors());
        }
    }

    /**
     * A batch submission asks a quote over its designs too (BR-25.1), in its own transaction, under the project's lock
     * and its designs' (the caller took them, in that order): added to the project's open request as
     * {@link #addLines} adds - a design already on it at the cartons asked now, the others kept - with the date, when
     * one is given; or a new request opens. Already checked by {@link #requireValidBatchAsk}. Written even when it asks
     * what the request already asks: the submission is new.
     *
     * @param designs the batch's designs, locked
     * @return the request asked
     */
    UUID openFromBatch(DesignProjectJpaEntity project, UUID actor, List<LineInput> asked,
                       LocalDate desiredDeliveryDate, List<LocalDate> desiredDeliveryDates,
                       Integer desiredBatchCount, Map<UUID, DesignDraftJpaEntity> designs, UUID deliveryAddressId) {
        DeliveryAddress address = addressOf(project.getCustomerId(), deliveryAddressId,
                "quoteRequest.deliveryAddressId");
        DesiredDelivery wish = wish(desiredDeliveryDate, desiredDeliveryDates, desiredBatchCount, "quoteRequest.");
        return mergeLines(project, actor, asked, wish, designs, false, address, "quoteRequest.lines[")
                .request().getId();
    }

    /**
     * What a batch submission asks, checked against what is asked and quoted now, before the preflight (BR-25.1: all or
     * nothing): the delivery address, and every design already on the open request of that address or on a quote of
     * the project in progress (flow audit 2026-12-03 §3.2). Read without a lock - {@link #openFromBatch} checks again
     * under the locks - so that a conflict refuses the batch before its designs are rendered and checked.
     *
     * @throws BusinessException 400 {@code QUOTE_REQUEST_ADDRESS_INVALID} on {@code quoteRequest.deliveryAddressId};
     *         409 {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} with {@code fieldErrors} on
     *         {@code quoteRequest.lines[i].whenAlreadyAsked}
     */
    void requireBatchAskable(UUID projectId, UUID actor, List<LineInput> asked, UUID deliveryAddressId) {
        DesignProjectJpaEntity project = projectService.own(projectId, actor);
        DeliveryAddress address = addressOf(project.getCustomerId(), deliveryAddressId,
                "quoteRequest.deliveryAddressId");
        Optional<DesignProjectQuoteRequestJpaEntity> open = requests.findOpen(projectId, address.key());
        Map<UUID, Integer> onRequest = open.map(r -> lines.findByRequestIdIn(List.of(r.getId())).stream()
                .collect(Collectors.toMap(DesignProjectQuoteRequestLineJpaEntity::getDraftId,
                        DesignProjectQuoteRequestLineJpaEntity::getCartons))).orElse(Map.of());
        Map<UUID, String> names = drafts.findAllById(asked.stream().map(LineInput::designId).toList()).stream()
                .collect(Collectors.toMap(DesignDraftJpaEntity::getId, DesignDraftJpaEntity::getName));
        resolveAsked(projectId, open.map(DesignProjectQuoteRequestJpaEntity::getId).orElse(null), onRequest, asked,
                names, "quoteRequest.lines[");
    }

    /** The request {@link #mergeLines} wrote, or found asking that already; {@code created} when it is new. */
    private record Merged(DesignProjectQuoteRequestJpaEntity request, boolean created) {
    }

    /**
     * Adds {@code asked} to the project's open request - the one way into it besides the customer's edit of every line
     * ({@link #request}), shared by {@link #addLines} and {@link #openFromBatch}: a design already on it takes the
     * cartons asked now, every other line stays; the date, when one is given, replaces the one asked. No request open,
     * a new one asks exactly {@code asked}. Every line it ends with must pass {@link #requireQuotable}.
     *
     * @param designs       the designs asked, locked, after the project; those the open request keeps that the
     *                      caller did not lock are locked here, in id order, before the request - each line's insert
     *                      takes a key-share lock on its design, which an approval holds while it waits on the request
     * @param quietWhenSame whether an ask that changes nothing answers with the request as it is - no line rewritten,
     *                      no history, no notice - as a second click on the same button does
     * @param address       the delivery address asked for: its open request is the one added to, or a new one opens
     *                      for it
     * @param field         where the lines sit in the body ({@code "lines["} or {@code "quoteRequest.lines["}), so a
     *                      refusal names the line as the client sent it
     */
    private Merged mergeLines(DesignProjectJpaEntity project, UUID actor, List<LineInput> asked,
                              DesiredDelivery desired, Map<UUID, DesignDraftJpaEntity> designs,
                              boolean quietWhenSame, DeliveryAddress address, String field) {
        Map<UUID, DesignDraftJpaEntity> onRequest = new HashMap<>(designs);
        requests.findOpen(project.getId(), address.key()).ifPresent(found -> lines.findByRequestIdIn(
                        List.of(found.getId())).stream()
                .map(DesignProjectQuoteRequestLineJpaEntity::getDraftId).filter(id -> !onRequest.containsKey(id))
                .sorted().forEach(id -> drafts.lockById(id).ifPresent(design -> {
                    entityManager.refresh(design);
                    onRequest.put(id, design);
                })));
        Optional<DesignProjectQuoteRequestJpaEntity> open = lockOpen(project.getId(), address.key());
        List<DesignProjectQuoteRequestLineJpaEntity> before = open
                .map(r -> lines.findByRequestIdIn(List.of(r.getId()))).orElse(List.of());
        Map<UUID, Integer> cartons = new LinkedHashMap<>();
        // Under the project's lock its open request only loses lines meanwhile (a design deleted), never gains one.
        before.stream().filter(line -> onRequest.containsKey(line.getDraftId()))
                .sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getDraftId))
                .forEach(line -> cartons.put(line.getDraftId(), line.getCartons()));
        Map<UUID, String> names = new HashMap<>();
        onRequest.forEach((id, design) -> names.put(id, design.getName()));
        cartons.putAll(resolveAsked(project.getId(), open.map(DesignProjectQuoteRequestJpaEntity::getId).orElse(null),
                Map.copyOf(cartons), asked, names, field));
        // The date, or the dates, when given replace what the request asked; else it keeps them (plan 2, section C).
        DesiredDelivery wish = desired.given() || open.isEmpty() ? desired : open.get().desiredDelivery();
        requireQuotable(project, cartons.keySet().stream().map(onRequest::get).toList());
        DesignProjectQuoteRequestJpaEntity request;
        String history;
        if (open.isPresent()) {
            request = open.get();
            if (quietWhenSame && sameAsk(request, before, cartons, wish)) {
                return new Merged(request, false);
            }
            // Deleted and flushed before the new lines go in: Hibernate would otherwise insert first and meet the key.
            lines.deleteAll(before);
            lines.flush();
            request.askAgain(wish);
            request = requests.saveAndFlush(request);
            history = "Request " + request.getId()
                    + (quietWhenSame ? " lines added: " : " asked again with a submission: ");
        } else {
            request = requests.saveAndFlush(new DesignProjectQuoteRequestJpaEntity(project.getId(), actor, wish,
                    address.id()));
            history = "Request " + request.getId() + (quietWhenSame ? ": " : " asked with a submission: ");
        }
        List<DesignProjectQuoteRequested.Line> facts = writeLines(request, cartons, onRequest,
                customerSkusOf(onRequest.values()), actor, wish.date(),
                asked.stream().map(LineInput::designId).collect(Collectors.toSet()));
        if (open.isPresent()) {
            linesChanged(request);
        }
        projectService.record(project, actor, ProjectEventType.PROJECT_QUOTE_REQUESTED, history
                + asked.stream().map(l -> l.designId() + " x" + l.cartons()).collect(Collectors.joining(", "))
                + deliveryHistory(wish));
        events.publishEvent(requested(request.getId(), project.getId(), project.getCustomerId(), facts, wish,
                clock.instant()));
        return new Merged(request, open.isEmpty());
    }

    /**
     * A design was approved (12 §4.5 step 17), under its lock: when it was the last design of its project's open
     * request not approved yet, the sales staff are told they can quote it (BR-25.2). Of two approvals of the last two
     * designs, queued on the request's lock, only the second finds none left: it reads the first's as committed.
     */
    void designApproved(UUID designId, Instant at) {
        List<DesignProjectQuoteRequestJpaEntity> found = lockOpenContaining(designId);
        if (found.isEmpty()) {
            return;
        }
        // This approval itself must be in the database the check reads.
        drafts.flush();
        UUID customerId = projects.findById(found.getFirst().getProjectId())
                .map(DesignProjectJpaEntity::getCustomerId).orElseThrow();
        // One request per delivery address may name it (flow audit 2026-12-03 §3): each is told on its own.
        found.forEach(request -> publishIfReady(request, customerId, at));
    }

    /**
     * A design was deleted (archived) by its customer, under its lock (BR-25.5): it leaves its project's open request.
     * A request left with no line closes, by nobody; otherwise the staff are told what it asks now - and, when the
     * design deleted was the last one waiting, that the rest can be quoted. No project history: see the class comment.
     */
    void dropDeleted(UUID designId, Instant at) {
        // One request per delivery address may name it (flow audit 2026-12-03 §3), locked in id order.
        lockOpenContaining(designId).forEach(request -> dropDeleted(request, designId, at));
    }

    private void dropDeleted(DesignProjectQuoteRequestJpaEntity request, UUID designId, Instant at) {
        UUID customerId = projects.findById(request.getProjectId()).map(DesignProjectJpaEntity::getCustomerId)
                .orElseThrow();
        List<DesignProjectQuoteRequestLineJpaEntity> before = lines.findByRequestIdIn(List.of(request.getId()));
        List<DesignProjectQuoteRequestLineJpaEntity> left = before.stream()
                .filter(l -> !l.getDraftId().equals(designId)).toList();
        // Ready before only if every other design was approved and so was this one - never, as it was a draft.
        boolean wasReady = requests.unapprovedDesigns(request.getId()).isEmpty();
        lines.deleteAll(before.stream().filter(l -> l.getDraftId().equals(designId)).toList());
        lines.flush();
        if (left.isEmpty()) {
            request.close(at, null);
            requests.saveAndFlush(request);
            events.publishEvent(new DesignProjectQuoteRequestClosed(request.getId(), request.getProjectId(), customerId,
                    null, at));
            return;
        }
        linesChanged(request);
        Map<UUID, String> skus = customerSkusOf(drafts.findAllById(left.stream()
                .map(DesignProjectQuoteRequestLineJpaEntity::getDraftId).toList()));
        events.publishEvent(new DesignProjectQuoteRequested(request.getId(), request.getProjectId(), customerId,
                left.stream().map(l -> new DesignProjectQuoteRequested.Line(l.getDraftId(), skus.get(l.getDraftId()),
                        l.getCartons())).toList(), request.getDesiredDeliveryDate(), at, null, null, null, null, null,
                request.getDesiredDeliveryDates()));
        if (!wasReady) {
            publishIfReady(request, customerId, at);
        }
    }

    /**
     * A salesperson closes a request with the quote drawn from it (since 18/12 through its pricing request): it no longer
     * reads as waiting, and the project asks again for its next order. Closing a closed request changes nothing.
     *
     * @throws BusinessException 404 for no such request
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-project-quote-request", resourceId = "#requestId")
    public ProjectQuoteRequestView close(UUID requestId, UUID actor) {
        return closeAs(requestId, actor, null);
    }

    /**
     * A salesperson closes a request without a quote, and says why (BR-25.3): one hung on a design returned and never
     * fixed, or settled otherwise with the customer. The customer reads the reason on the request and its card.
     * Closing a closed request changes nothing, its reason included.
     *
     * @throws BusinessException 400 for a blank reason or one over {@value #MAX_CLOSE_REASON} characters; 404 for no
     *         such request and for one of a customer the actor may not act for (owner decision 2026-12-14: the Sales
     *         box does not list it); 409 {@code QUOTE_REQUEST_MERGE_PENDING} for a merge ask still waiting (audit
     *         round 2 Q4)
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-project-quote-request", resourceId = "#requestId")
    public ProjectQuoteRequestView closeByStaff(UUID requestId, UUID actor, String reason) {
        String why = reason == null ? "" : reason.strip();
        if (why.isEmpty() || why.length() > MAX_CLOSE_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say why the request is closed",
                    List.of(FieldError.localized("reason", "reason must be 1 to " + MAX_CLOSE_REASON + " characters",
                            "Size", "refusal.design.closeReasonRequired", MAX_CLOSE_REASON)), Map.of(),
                    "refusal.design.closeReasonRequired", MAX_CLOSE_REASON);
        }
        return closeAs(requestId, actor, why);
    }

    private ProjectQuoteRequestView closeAs(UUID requestId, UUID actor, String reason) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        LockedRequest locked = lockProjectRequest(requestId);
        DesignProjectQuoteRequestJpaEntity request = locked.request();
        if (reason != null) {
            // Audit round 2 Q4: a salesperson closes only a request of a customer they may act for (14 BR-25), and
            // one of another salesperson's customer is answered as if it did not exist, as the Sales box hides it
            // (owner decision 2026-12-14) ...
            if (salesOwnership != null && !salesOwnership.mayActFor(actor, locked.project().getCustomerId(),
                    BusinessCalendar.date(clock.instant()))) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
            // ... and never a merge ask still waiting: closed, it would be dropped with no answer, and the quote it
            // asked to change would wait for it for ever. Sales decline it with the reason the customer reads.
            if (request.mergeState() == com.stockflow.design.internal.domain.MergeAsk.State.PENDING) {
                throw new BusinessException(ErrorCode.QUOTE_REQUEST_MERGE_PENDING, ("Request %s waits for a merge "
                        + "into a quote: decline the merge with a reason, or merge it, instead of closing it")
                        .formatted(request.getId())).localized("refusal.design.closeMergePending");
            }
        }
        if (request.getStatus() == QuoteRequestStatus.OPEN) {
            Instant now = clock.instant();
            if (reason == null) {
                request.close(now, actor);
            } else {
                request.closeByStaff(now, actor, reason);
            }
            request = requests.saveAndFlush(request);
            // Only on the move itself: closing a closed request changes nothing and tells nobody.
            events.publishEvent(new DesignProjectQuoteRequestClosed(request.getId(), request.getProjectId(),
                    locked.project().getCustomerId(), actor, now));
        }
        return views(List.of(request)).getFirst();
    }

    /**
     * Decision of 19/12/2026: Sales cancelled the pricing request confirmed from this request (cancelled, not superseded
     * by a revision): nothing answers it any more, so it is OPEN again - Sales confirm it anew, and the customer's
     * progress reads "Đang chốt yêu cầu" again instead of ending there. In the cancellation's transaction, under the
     * project's lock. It stays as it is when it is open already, when it was merged into a quote, or when the customer
     * asked again meanwhile with another request open for the same project and address (at most one:
     * {@code uk_design_project_quote_request_open_address}) - that one is what Sales confirm.
     *
     * @return whether it opened again
     * @throws BusinessException 404 for no such request
     */
    public boolean reopenAfterPricingCancelled(UUID requestId) {
        LockedRequest locked = lockProjectRequest(requestId);
        DesignProjectQuoteRequestJpaEntity request = locked.request();
        if (request.getStatus() != QuoteRequestStatus.CLOSED || request.getMergedIntoQuoteId() != null
                || requests.findOpen(request.getProjectId(), request.getAddressKey()).isPresent()) {
            return false;
        }
        request.reopen();
        requests.saveAndFlush(request);
        return true;
    }

    /** 14 BR-25, audit round 2 Q4: who may close a request of the customer; set after construction. */
    private com.stockflow.customer.api.SalesOwnership salesOwnership;

    @org.springframework.beans.factory.annotation.Autowired
    void salesOwnership(com.stockflow.customer.api.SalesOwnership salesOwnership) {
        this.salesOwnership = salesOwnership;
    }

    /**
     * The request, locked after its project - the order every writer of it under the project takes - and read as it
     * is now: what a salesperson's quote is drawn from, so that no line is added, changed or dropped meanwhile.
     *
     * @throws BusinessException 404 for no such request
     */
    LockedRequest lockProjectRequest(UUID requestId) {
        UUID projectId = requests.findById(requestId).map(DesignProjectQuoteRequestJpaEntity::getProjectId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        DesignProjectJpaEntity project = projects.lockById(projectId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        DesignProjectQuoteRequestJpaEntity request = lockFresh(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return new LockedRequest(project, request);
    }

    /** The request as read under {@link #lockProjectRequest}: what a quote is drawn from. */
    ProjectQuoteRequestView lockedView(UUID requestId) {
        return views(List.of(lockProjectRequest(requestId).request())).getFirst();
    }

    /** One request as read, whoever asks: the chat's quote request card of several lines (16 §4.2). */
    @Transactional(readOnly = true)
    public Optional<ProjectQuoteRequestView> find(UUID requestId) {
        return requests.findById(requestId).map(request -> views(List.of(request)).getFirst());
    }

    /**
     * The open project requests naming the design - one per delivery address at most (flow audit 2026-12-03 §3) - in
     * id order: their chat cards follow the design (B40).
     */
    @Transactional(readOnly = true)
    public List<UUID> openRequestsOf(UUID designId) {
        return requests.findOpenContaining(designId).stream().map(DesignProjectQuoteRequestJpaEntity::getId).toList();
    }

    /** The project's quote requests, the newest first, whoever asks: the caller checked who may read them. */
    @Transactional(readOnly = true)
    public List<ProjectQuoteRequestView> ofProject(UUID projectId) {
        return views(requests.findByProjectIdOrderByCreatedAtDescIdDesc(projectId));
    }

    /** The project's quote requests, the newest first, to its owner. */
    @Transactional(readOnly = true)
    public List<ProjectQuoteRequestView> ofProject(UUID projectId, UUID actor) {
        projectService.own(projectId, actor);
        return views(requests.findByProjectIdOrderByCreatedAtDescIdDesc(projectId));
    }

    /** The sales staff's list, the one changed last first (SORT-COL-0303), of every customer or one, in any status or {@code status}. */
    @Transactional(readOnly = true)
    public Page<ProjectQuoteRequestView> list(UUID customerId, QuoteRequestStatus status, Pageable page) {
        return list(customerId, status, null, null, page);
    }

    /**
     * The same, of the customers {@code customerIds} when it is not null (the Sales box: those the caller may act for,
     * or only those they own or cover today, role screens Q-4) and, {@code ready} not null, of requests whose every design is APPROVED (true, the
     * {@code approvedCount == lineCount} the list shows) or not (false). An empty {@code customerIds} answers an empty
     * page without a read.
     */
    @Transactional(readOnly = true)
    public Page<ProjectQuoteRequestView> list(UUID customerId, QuoteRequestStatus status,
                                              java.util.Set<UUID> customerIds, Boolean ready, Pageable page) {
        return list(customerId, status, customerIds, ready, null, page);
    }

    /** The same, of one project when {@code projectId} is not null (flow audit 2026-12-03 §3.3). */
    @Transactional(readOnly = true)
    public Page<ProjectQuoteRequestView> list(UUID customerId, QuoteRequestStatus status,
                                              java.util.Set<UUID> customerIds, Boolean ready, UUID projectId,
                                              Pageable page) {
        if (customerIds != null && customerIds.isEmpty()) {
            return Page.empty(page);
        }
        Page<DesignProjectQuoteRequestJpaEntity> found = requests.findAll(
                DesignProjectQuoteRequestJpaRepository.listed(customerId, status, customerIds, ready, projectId),
                Pages.of(page.getPageNumber(), page.getPageSize(),
                        com.stockflow.common.persistence.SortWhitelist.updatedFirst()));
        return new PageImpl<>(views(found.getContent()), found.getPageable(), found.getTotalElements());
    }

    /** The customer of the project, active: what a batch submission asking a quote requires, read in its plan. */
    void requireActiveCustomer(UUID actor, UUID projectId) {
        requireActiveCustomer(actor, projectService.own(projectId, actor));
    }

    /**
     * What the customer asks, checked before anything is locked: each design named once, 1 to
     * {@value QuoteRequestRules#MAX_CARTONS} cartons, the date today or later.
     *
     * @return the designs named
     */
    Set<UUID> requireValidAsk(List<LineInput> wanted, LocalDate desiredDeliveryDate) {
        Set<UUID> named = new HashSet<>();
        LocalDate today = BusinessCalendar.date(clock.instant());
        for (int i = 0; i < wanted.size(); i++) {
            LineInput line = wanted.get(i);
            if (line == null || line.designId() == null || !named.add(line.designId())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Each design is named once in a request")
                        .localized("refusal.design.projectDesignTwice");
            }
            QuoteRequestRules.requireValid(line.cartons(), null, today, "lines[" + i + "].");
        }
        // One date for every line, at the top of the body: refused under its own name, not under a line's.
        QuoteRequestRules.requireValid(1, desiredDeliveryDate, today, "");
        return named;
    }

    /**
     * The designs the request will name, locked in id order after the project and before the request - a line's insert
     * takes a key-share lock on its design, which an approval or a deletion holds while it waits on the request - and
     * read as they are now: those {@code asked}, each of the project and askable, and those the open request
     * {@code kept}, as they are.
     */
    Map<UUID, DesignDraftJpaEntity> lockDesigns(UUID projectId, Set<UUID> asked, Collection<UUID> kept) {
        Map<UUID, DesignDraftJpaEntity> designs = new LinkedHashMap<>();
        for (UUID id : Stream.concat(asked.stream(), kept.stream()).distinct().sorted().toList()) {
            Optional<DesignDraftJpaEntity> found = drafts.lockById(id);
            if (!asked.contains(id)) {
                found.ifPresent(design -> {
                    entityManager.refresh(design);
                    designs.put(id, design);
                });
                continue;
            }
            DesignDraftJpaEntity design = found.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            entityManager.refresh(design);
            if (!projectId.equals(design.getProjectId())) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
            requireAskable(design);
            designs.put(id, design);
        }
        return designs;
    }

    /** {@link DesignProjectRules#requireQuotable} over the designs a request would name, read under their locks. */
    private static void requireQuotable(DesignProjectJpaEntity project, Collection<DesignDraftJpaEntity> named) {
        DesignProjectRules.requireQuotable(project.getStatus(), named.stream()
                .filter(design -> design.getStatus() != DesignStatus.APPROVED).map(DesignDraftJpaEntity::getId)
                .toList());
    }

    /**
     * The open request - the one the customer named, checked by the caller - at the version they read, when they name
     * one: a line added meanwhile, by another tab, a submission or the add button, would otherwise be lost by an edit
     * of every line. None open is a conflict too (the caller refuses a named request that closed first).
     */
    private static void requireVersion(Optional<DesignProjectQuoteRequestJpaEntity> open, Long version) {
        if (version != null && open.map(request -> request.getVersion() != version).orElse(true)) {
            throw new BusinessException(ErrorCode.CONFLICT,
                    "The quote request changed meanwhile; reload it and try again").localized("refusal.design.quoteRequestChanged");
        }
    }

    /**
     * The request's lines changed while its own row may not have: its version moves all the same, or an edit naming
     * the version read before would drop the change unseen.
     */
    private void linesChanged(DesignProjectQuoteRequestJpaEntity request) {
        entityManager.lock(request, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
    }

    /** Whether {@code asked} on {@code date} is what the open request already asks: the same designs, cartons, day. */
    private static boolean sameAsk(DesignProjectQuoteRequestJpaEntity request,
                                   List<DesignProjectQuoteRequestLineJpaEntity> before, Map<UUID, Integer> asked,
                                   DesiredDelivery wish) {
        Map<UUID, Integer> was = before.stream().collect(Collectors.toMap(
                DesignProjectQuoteRequestLineJpaEntity::getDraftId, DesignProjectQuoteRequestLineJpaEntity::getCartons));
        return was.equals(asked) && request.desiredDelivery().equals(wish);
    }

    /**
     * When the customer would like the goods, checked (plan 2 of 2026-12-04, section C): the date, and the dates when
     * they suggest several deliveries, ordered, the first of them the date.
     *
     * @param field where the request sits in the body ({@code ""} or {@code "quoteRequest."})
     */
    DesiredDelivery wish(LocalDate desiredDeliveryDate, List<LocalDate> desiredDeliveryDates, String field) {
        return DesiredDelivery.asked(desiredDeliveryDate, desiredDeliveryDates, BusinessCalendar.date(clock.instant()),
                field);
    }

    /** {@link #wish(LocalDate, List, String)} with the number of deliveries asked (HOP-DONG-API §10). */
    DesiredDelivery wish(LocalDate desiredDeliveryDate, List<LocalDate> desiredDeliveryDates,
                         Integer desiredBatchCount, String field) {
        return DesiredDelivery.asked(desiredDeliveryDate, desiredDeliveryDates, desiredBatchCount,
                BusinessCalendar.date(clock.instant()), field);
    }

    /** The delivery asked, as the project's history records it. */
    static String deliveryHistory(DesiredDelivery wish) {
        if (!wish.dates().isEmpty()) {
            return "; deliveries by " + wish.dates().stream().map(LocalDate::toString)
                    .collect(Collectors.joining(", "));
        }
        return wish.date() == null ? "" : "; delivery by " + wish.date();
    }

    /** What the sales staff are told of an ordinary request asked or changed. */
    private static DesignProjectQuoteRequested requested(UUID requestId, UUID projectId, UUID customerId,
                                                         List<DesignProjectQuoteRequested.Line> facts,
                                                         DesiredDelivery wish, Instant at) {
        return new DesignProjectQuoteRequested(requestId, projectId, customerId, facts, wish.date(), at, null, null,
                null, null, null, wish.dates());
    }

    /** The customer emptied the request (BR-25.4): it closes, by nobody, with no reason. */
    private Asked emptied(DesignProjectJpaEntity project, UUID requestId, Long version, UUID addressKey) {
        Optional<DesignProjectQuoteRequestJpaEntity> open = lockOpen(project.getId(), addressKey);
        if (requestId != null && open.map(r -> !r.getId().equals(requestId)).orElse(true)) {
            requireOpenAsNamed(lockFresh(requestId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));
        }
        requireVersion(open, version);
        if (open.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A project quote request names at least one design").localized("refusal.design.projectNoLine");
        }
        DesignProjectQuoteRequestJpaEntity request = open.get();
        Instant now = clock.instant();
        request.close(now, null);
        request = requests.saveAndFlush(request);
        events.publishEvent(new DesignProjectQuoteRequestClosed(request.getId(), project.getId(),
                project.getCustomerId(), null, now));
        return new Asked(views(List.of(request)).getFirst(), false);
    }

    /**
     * A request the customer names must still be open: one a quote answered says so - the quote is the answer, the
     * customer asks anew - and one closed otherwise says it is closed.
     */
    private void requireOpenAsNamed(DesignProjectQuoteRequestJpaEntity request) {
        if (request.getStatus() == QuoteRequestStatus.OPEN) {
            return;
        }
        RequestOutcomes.Outcome outcome = outcomes.ofProjectRequests(List.of(new RequestOutcomes.Closed(
                request.getId(), request.getStatus(), request.getClosedBy())), true)
                .getOrDefault(request.getId(), RequestOutcomes.Outcome.NONE);
        if (RequestOutcomes.QUOTED.equals(outcome.closedOutcome())) {
            throw new BusinessException(ErrorCode.QUOTE_REQUEST_ALREADY_QUOTED,
                    "A quote already answered this request; ask a new one", List.of(),
                    outcome.quoteId() == null ? Map.of() : Map.of("quoteId", outcome.quoteId().toString()),
                    "refusal.design.requestAlreadyQuoted");
        }
        throw new BusinessException(ErrorCode.DESIGN_QUOTE_REQUEST_CLOSED, "This request is closed; ask a new one")
                .localized("refusal.design.requestNotOpen");
    }

    /**
     * What a project request may name (BR-25): a design waiting for review (for Sales or the coordinator, plan §11),
     * one returned for changes - a draft once
     * reviewed - or an approved one. A draft never submitted is asked with its submission; a deleted one not at all.
     */
    private static void requireAskable(DesignDraftJpaEntity design) {
        DesignStatus status = design.getStatus();
        boolean returned = status == DesignStatus.DRAFT && design.getReviewedAt() != null;
        if (status != DesignStatus.APPROVED && status != DesignStatus.PENDING_REVIEW
                && status != DesignStatus.SALES_REVIEW && !returned) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_APPROVED,
                    "This design is " + status + "; a project request takes a design waiting for review, returned or "
                            + "approved", List.of(), Map.of("designIds", List.of(design.getId().toString())),
                    "refusal.design.notEligibleForProjectQuote", new Label("DesignStatus", status.name()));
        }
    }

    /** The project's open request of one address key, locked and read as it is now; none if it closed meanwhile. */
    private Optional<DesignProjectQuoteRequestJpaEntity> lockOpen(UUID projectId, UUID addressKey) {
        return requests.findOpen(projectId, addressKey).flatMap(found -> lockFresh(found.getId()))
                .filter(r -> r.getStatus() == QuoteRequestStatus.OPEN);
    }

    /**
     * The open requests naming the design, locked in id order and checked again under the lock: still open, still
     * naming it.
     */
    private List<DesignProjectQuoteRequestJpaEntity> lockOpenContaining(UUID designId) {
        return requests.findOpenContaining(designId).stream()
                .sorted(Comparator.comparing(DesignProjectQuoteRequestJpaEntity::getId))
                .map(found -> lockFresh(found.getId())).flatMap(Optional::stream)
                .filter(r -> r.getStatus() == QuoteRequestStatus.OPEN)
                .filter(r -> lines.findByRequestIdIn(List.of(r.getId())).stream()
                        .anyMatch(l -> l.getDraftId().equals(designId)))
                .toList();
    }

    /**
     * The request, locked and read as it is now. Locked by reading it again rather than by a locking query: a copy
     * this transaction read before, unlocked, may be older than the row - its lines changed meanwhile move its version
     * - and Hibernate refuses to lock a copy older than the row it finds.
     */
    Optional<DesignProjectQuoteRequestJpaEntity> lockFresh(UUID requestId) {
        return requests.findById(requestId).map(request -> {
            entityManager.refresh(request, LockModeType.PESSIMISTIC_WRITE);
            return request;
        });
    }

    /** Tells the staff the request can be quoted, when every design on it is approved as committed now. */
    private void publishIfReady(DesignProjectQuoteRequestJpaEntity request, UUID customerId, Instant at) {
        if (!requests.unapprovedDesigns(request.getId()).isEmpty()) {
            return;
        }
        int count = lines.findByRequestIdIn(List.of(request.getId())).size();
        if (count > 0) {
            events.publishEvent(new DesignProjectQuoteRequestReady(request.getId(), request.getProjectId(), customerId,
                    count, at));
        }
    }

    /**
     * The request's lines, one per design at its cartons, flushed; the designs {@code asked} now get a line of history
     * each - one a batch only kept on the request was asked before. The event's lines back.
     */
    private List<DesignProjectQuoteRequested.Line> writeLines(DesignProjectQuoteRequestJpaEntity request,
                                                              Map<UUID, Integer> cartons,
                                                              Map<UUID, DesignDraftJpaEntity> designs,
                                                              Map<UUID, String> skus, UUID actor, LocalDate date,
                                                              Set<UUID> asked) {
        List<DesignProjectQuoteRequested.Line> facts = new ArrayList<>();
        cartons.forEach((designId, count) -> {
            lines.save(new DesignProjectQuoteRequestLineJpaEntity(request.getId(), designId, count));
            if (asked.contains(designId)) {
                decisions.save(new DesignDecisionJpaEntity(designs.get(designId), actor,
                        DesignDecisionType.QUOTE_REQUESTED.name(), count + " carton(s)"
                        + (date == null ? "" : ", delivery by " + date) + ", project request " + request.getId()));
            }
            facts.add(new DesignProjectQuoteRequested.Line(designId, skus.get(designId), count));
        });
        lines.flush();
        return facts;
    }

    void requireActiveCustomer(UUID actor, DesignProjectJpaEntity project) {
        CustomerSummary customer = customers.findByUserId(actor)
                .filter(found -> found.customerId().equals(project.getCustomerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (!"ACTIVE".equals(customer.status())) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_ACTIVE,
                    "The customer is " + customer.status() + "; only an active customer asks for a quote")
                    .localized("refusal.design.customerNotActive", new Label("CustomerStatus", customer.status()));
        }
    }

    /** The customer's own SKU of each approved design, read once for the lot. */
    Map<UUID, String> customerSkusOf(Collection<DesignDraftJpaEntity> designs) {
        List<UUID> approved = designs.stream().filter(d -> d.getStatus() == DesignStatus.APPROVED)
                .map(DesignDraftJpaEntity::getId).toList();
        if (approved.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> snapshotOf = snapshots.snapshotsOf(approved).stream()
                .collect(Collectors.toMap(DesignSnapshotJpaRepository.SnapshotOf::getDraftId,
                        DesignSnapshotJpaRepository.SnapshotOf::getId));
        Map<UUID, CustomerSku> bySnapshot = customerSkus.ofSnapshots(snapshotOf.values());
        Map<UUID, String> skus = new HashMap<>();
        snapshotOf.forEach((design, snapshot) -> {
            CustomerSku sku = bySnapshot.get(snapshot);
            if (sku != null) {
                skus.put(design, sku.sku());
            }
        });
        return skus;
    }

    /** When Sales forwarded each of {@code designs} waiting for the coordinator; no statement when none waits. */
    private Map<UUID, Instant> forwardedAt(Collection<DesignDraftJpaEntity> designs) {
        List<UUID> waiting = designs.stream().filter(d -> d.getStatus() == DesignStatus.PENDING_REVIEW)
                .map(DesignDraftJpaEntity::getId).toList();
        if (waiting.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Instant> at = new HashMap<>();
        for (Object[] row : waits.forwardedWaiting(waiting)) {
            at.put((UUID) row[0], (Instant) row[1]);
        }
        return at;
    }

    /** Requests as read: their lines, designs, projects, customers and SKUs read once for the lot. */
    List<ProjectQuoteRequestView> views(List<DesignProjectQuoteRequestJpaEntity> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<DesignProjectQuoteRequestLineJpaEntity>> linesOf = lines.findByRequestIdIn(found.stream()
                .map(DesignProjectQuoteRequestJpaEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(DesignProjectQuoteRequestLineJpaEntity::getRequestId));
        Map<UUID, DesignDraftJpaEntity> designs = drafts.findAllById(linesOf.values().stream().flatMap(List::stream)
                        .map(DesignProjectQuoteRequestLineJpaEntity::getDraftId).distinct().toList()).stream()
                .collect(Collectors.toMap(DesignDraftJpaEntity::getId, Function.identity()));
        Map<UUID, String> skus = customerSkusOf(designs.values());
        // When Sales forwarded the designs still waiting for the coordinator: one statement, only when one waits.
        Map<UUID, Instant> forwarded = forwardedAt(designs.values());
        Map<UUID, DesignProjectJpaEntity> projectsById = projects.findAllById(found.stream()
                        .map(DesignProjectQuoteRequestJpaEntity::getProjectId).distinct().toList()).stream()
                .collect(Collectors.toMap(DesignProjectJpaEntity::getId, Function.identity()));
        Map<UUID, String> names = customers.fullNames(projectsById.values().stream()
                .map(DesignProjectJpaEntity::getCustomerId).collect(Collectors.toSet()));
        Map<UUID, String> addresses = customers.addressLabels(found.stream()
                .map(DesignProjectQuoteRequestJpaEntity::getDeliveryAddressId).filter(Objects::nonNull)
                .collect(Collectors.toSet()));
        // Where else each design is quoted, read once for the lot: what an open request's line is "a reorder of".
        Map<UUID, List<AlreadyOn>> quoted = alreadyQuoted(designs.values().stream().collect(Collectors.toMap(
                DesignDraftJpaEntity::getId, DesignDraftJpaEntity::getProjectId)));
        Map<UUID, com.stockflow.design.spi.RequestQuotes.Answer> mergeQuotes = outcomes.quotes(found.stream()
                .flatMap(r -> java.util.stream.Stream.of(r.getMergeQuoteId(), r.getMergedIntoQuoteId())).toList());
        return found.stream().map(request -> {
            DesignProjectJpaEntity project = projectsById.get(request.getProjectId());
            List<LineView> inRequest = linesOf.getOrDefault(request.getId(), List.of()).stream()
                    .sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getDraftId))
                    .map(line -> {
                        DesignDraftJpaEntity design = designs.get(line.getDraftId());
                        // The reviewer's notes of a design returned to draft: what the customer fixes or drops.
                        boolean returned = design.getStatus() == DesignStatus.DRAFT && design.getReviewedAt() != null;
                        return new LineView(design.getId(), design.getName(), design.getStatus(),
                                skus.get(design.getId()), line.getCartons(), returned ? design.getReviewNotes() : null,
                                quoted.getOrDefault(design.getId(), List.of()),
                                DesignStatusSince.of(design.getStatus(), design.getCreatedAt(),
                                        design.getReviewRequestedAt(), design.getReviewedAt(),
                                        design.getArchivedAt(), forwarded.get(design.getId())));
                    }).toList();
            UUID address = request.getDeliveryAddressId();
            return new ProjectQuoteRequestView(request.getId(), project.getId(), project.getName(),
                    project.getCustomerId(), names.get(project.getCustomerId()), request.getDesiredDeliveryDate(),
                    request.getRequestedBy(), request.getCreatedAt(), request.getStatus(), request.getClosedAt(),
                    request.getClosedBy(), request.getCloseReason(), inRequest, request.getVersion(), address,
                    address == null ? null : addresses.get(address),
                    mergeView(request, linesOf.getOrDefault(request.getId(), List.of()), mergeQuotes),
                    request.getDesiredDeliveryDates(), request.getDesiredBatchCount());
        }).toList();
    }

    /** The merge ask of {@code request}, null on an ordinary one; quote numbers as Sales read them. */
    private static MergeView mergeView(DesignProjectQuoteRequestJpaEntity request,
                                       List<DesignProjectQuoteRequestLineJpaEntity> requestLines,
                                       Map<UUID, com.stockflow.design.spi.RequestQuotes.Answer> quotes) {
        if (request.getMergeQuoteId() == null) {
            return null;
        }
        var asked = quotes.get(request.getMergeQuoteId());
        var into = request.getMergedIntoQuoteId() == null ? null : quotes.get(request.getMergedIntoQuoteId());
        Map<UUID, String> onExisting = new LinkedHashMap<>();
        requestLines.stream().filter(line -> line.getOnExisting() != null)
                .sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getDraftId))
                .forEach(line -> onExisting.put(line.getDraftId(), line.getOnExisting().name()));
        return new MergeView(request.getMergeQuoteId(), asked == null ? null : asked.quoteNumber(),
                asked != null && asked.sent(), request.mergeState().name(), request.getMergedIntoQuoteId(),
                into == null ? null : into.quoteNumber(), into != null && into.sent(), request.getMergeDeclineReason(),
                request.getMergeDecidedAt(), Map.copyOf(onExisting));
    }

    // ------------------------------------------------- flow audit 2026-12-03 §3: the address, asking again, options

    /**
     * What the customer may ask a quote for now, and where (flow audit 2026-12-03 §3.4) - read, not locked: the
     * project, the delivery address (the one named, else the default SHIPPING one, else none), the open request of that
     * address, the project's deals in progress, and its approved designs with where each is already asked or quoted.
     * A closed project answers too: its approved designs are reordered through a request (BR-23.5).
     *
     * @throws BusinessException 400 {@code QUOTE_REQUEST_ADDRESS_INVALID} on {@code deliveryAddressId}; 404 for anyone
     *         but the project's owner
     */
    @Transactional(readOnly = true)
    public QuoteOptions options(UUID projectId, UUID actor, UUID deliveryAddressId) {
        DesignProjectJpaEntity project = projectService.own(projectId, actor);
        DeliveryAddress address = addressOf(project.getCustomerId(), deliveryAddressId, "deliveryAddressId");
        List<DesignProjectQuoteRequestJpaEntity> open = requests.findOpenOf(projectId);
        ProjectQuoteRequestView openHere = views(open.stream()
                .filter(r -> r.getAddressKey().equals(address.key())).toList()).stream().findFirst().orElse(null);
        List<DesignDraftJpaEntity> approved = drafts.approvedInProject(projectId);
        Map<UUID, String> skus = customerSkusOf(approved);
        Map<UUID, List<AlreadyOn>> where = new HashMap<>();
        lines.findByRequestIdIn(open.stream().map(DesignProjectQuoteRequestJpaEntity::getId).toList()).stream()
                .sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getRequestId))
                .forEach(line -> where.computeIfAbsent(line.getDraftId(), k -> new ArrayList<>())
                        .add(new AlreadyOn("REQUEST", line.getRequestId(), null, null, line.getCartons())));
        // Audit 2026-12-04: a merge ask still waiting holds its designs too - asked again, they would be quoted twice.
        Map<UUID, UUID> mergeInto = new HashMap<>();
        requests.findPendingMergesOf(projectId).forEach(ask -> mergeInto.put(ask.getId(), ask.getMergeQuoteId()));
        if (!mergeInto.isEmpty()) {
            lines.findByRequestIdIn(List.copyOf(mergeInto.keySet())).stream()
                    .sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getRequestId))
                    .forEach(line -> where.computeIfAbsent(line.getDraftId(), k -> new ArrayList<>())
                            .add(new AlreadyOn("MERGE_ASK", line.getRequestId(), mergeInto.get(line.getRequestId()),
                                    null, line.getCartons())));
        }
        alreadyQuoted(approved.stream().collect(Collectors.toMap(DesignDraftJpaEntity::getId,
                DesignDraftJpaEntity::getProjectId))).forEach((design, quotes) ->
                where.computeIfAbsent(design, k -> new ArrayList<>()).addAll(quotes));
        ProjectDeals source = deals.getIfAvailable();
        List<ProjectDeals.Deal> live = source == null ? List.of() : source.liveDeals(List.of(projectId),
                        clock.instant()).getOrDefault(projectId, List.of()).stream()
                .filter(deal -> deal.stage() != ProjectDeals.Stage.SIGNED_CONTRACT).toList();
        // §4.2: the merge ask waiting on each quote, one statement for the lot.
        Map<UUID, UUID> pending = new HashMap<>();
        if (!live.isEmpty()) {
            requests.findPendingMerges(live.stream().filter(deal -> deal.stage() != ProjectDeals.Stage.PRICING)
                            .map(ProjectDeals.Deal::quoteId).toList())
                    .forEach(ask -> pending.put(ask.getMergeQuoteId(), ask.getId()));
        }
        List<DealOption> inProgress = live.stream().map(deal -> {
            String refusal = deal.mergeRefusal() != null ? deal.mergeRefusal()
                    : deal.deliveryAddressId() != null && !deal.deliveryAddressId().equals(address.key())
                    ? "OTHER_ADDRESS" : null;
            return new DealOption(whereOf(deal), shownQuoteId(deal), shownQuoteNumber(deal), deal.quoteVersion(),
                    deal.quoteStatus(), deal.orderNumber(), deal.contractStatus(), deal.deliveryAddressId(),
                    deal.deliveryLabel(), refusal == null, refusal, pending.get(deal.quoteId()), baseQuoteIdOf(deal),
                    deal.stage() == ProjectDeals.Stage.UNSIGNED_ORDER ? deal.supplementNumber() : null);
        }).toList();
        return new QuoteOptions(new ProjectRef(project.getId(), project.getName(), project.getStatus().name()),
                address, openHere, inProgress, approved.stream().map(design -> new DesignOption(design.getId(),
                design.getName(), skus.get(design.getId()), design.getStatus(),
                List.copyOf(where.getOrDefault(design.getId(), List.of())))).toList());
    }

    /** The project, as the quote options name it. */
    public record ProjectRef(UUID id, String name, String status) {
    }

    /**
     * A deal of the project in progress (flow audit 2026-12-03 §3.4): {@code kind} QUOTE for a quote, SUPPLEMENT for an
     * order whose contract nobody signed yet; {@code quoteNumber} null for a quote never sent. {@code mergeable}: the
     * customer may ask to merge the designs into it from the address asked (§4.2), else {@code notMergeableReason}
     * ({@code EXPIRED}, {@code ACCEPTED_CONVERT_FIRST}, {@code CUSTOMER_SIGNED}, {@code SIGNED}, {@code ORDER_NOT_DRAFT},
     * {@code OTHER_ADDRESS}, ...); {@code pendingMergeAsk}, the merge ask waiting on it - a new ask folds into it.
     *
     * <p>A SUPPLEMENT deal names the order's open supplementary quote in {@code quoteId} (null while the order has
     * none: Sales open one when they merge) and its number in {@code supplementNumber} once sent, and the quote the
     * order was placed from in {@code baseQuoteId}; {@code quoteVersion} and {@code status} are the base quote's, which
     * a merge ask locks and versions. A merge ask may name either id: a supplement's is taken as its base
     * ({@link ProjectDeals#dealQuoteOf}). A QUOTE deal has no {@code baseQuoteId}.</p>
     */
    public record DealOption(String kind, UUID quoteId, String quoteNumber, long quoteVersion, String status,
                             String orderNumber, String contractStatus, UUID deliveryAddressId,
                             String deliveryAddressLabel, boolean mergeable, String notMergeableReason,
                             UUID pendingMergeAsk, UUID baseQuoteId, String supplementNumber) {
    }

    /** An approved design of the project, and where it is already asked or quoted. */
    public record DesignOption(UUID designId, String name, String customerSku, DesignStatus status,
                               List<AlreadyOn> alreadyOn) {
    }

    /** {@link #options}'s answer; {@code openRequest} is null when none is open for the address. */
    public record QuoteOptions(ProjectRef project, DeliveryAddress deliveryAddress, ProjectQuoteRequestView openRequest,
                               List<DealOption> deals, List<DesignOption> designs) {
    }

    /**
     * The address a request is asked for: {@code asked}, a SHIPPING address of the customer; or, none asked, the
     * customer's default SHIPPING address, or none at all when they have none (flow audit 2026-12-03 §3.2). Read from
     * the book now: a request keeps the id, the book keeps what it says.
     *
     * @throws BusinessException 400 {@code QUOTE_REQUEST_ADDRESS_INVALID} on {@code field} for an address not a SHIPPING
     *         one of this customer - another customer's, a BILLING one, one deleted
     */
    DeliveryAddress addressOf(UUID customerId, UUID asked, String field) {
        List<CustomerAddressSummary> book = customers.listAddresses(customerId, null, true);
        if (asked != null) {
            return book.stream().filter(a -> a.addressId().equals(asked) && "SHIPPING".equals(a.type())).findFirst()
                    .map(a -> new DeliveryAddress(a.addressId(), labelOf(a)))
                    .orElseThrow(() -> addressInvalid(field));
        }
        return book.stream().filter(a -> "SHIPPING".equals(a.type()) && a.defaultAddress()).findFirst()
                .map(a -> new DeliveryAddress(a.addressId(), labelOf(a))).orElse(new DeliveryAddress(null, null));
    }

    private static String labelOf(CustomerAddressSummary address) {
        return Stream.of(address.line1(), address.wardName(), address.provinceName())
                .filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
    }

    private static BusinessException addressInvalid(String field) {
        String message = "The delivery address is a SHIPPING address of the project's customer, as the request has it";
        return new BusinessException(ErrorCode.QUOTE_REQUEST_ADDRESS_INVALID, message,
                List.of(FieldError.localized(field, message, "ShippingAddress", "refusal.quoteRequest.addressInvalid")),
                Map.of(), "refusal.quoteRequest.addressInvalid");
    }

    /**
     * A design asked again that the customer must choose for (flow audit 2026-12-03 §3.2), as {@code details.conflicts}
     * carries it on 409 {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} - one shape for an ordinary request and a merge ask
     * ({@link QuoteRequestMergeService}), so the storefront reads one: {@code index} (the line asked), {@code designId},
     * {@code designName}, {@code where} (REQUEST, QUOTE, SUPPLEMENT), {@code requestId} / {@code quoteId} /
     * {@code baseQuoteId} / {@code quoteNumber} when there is one, {@code cartonsNow}, {@code cartonsAsked},
     * {@code choices} (the {@code whenAlreadyAsked} that would be taken) and {@code reason}.
     */
    record Conflict(int index, UUID designId, String designName, String where, UUID requestId, UUID quoteId,
                    String quoteNumber, int cartonsNow, int cartonsAsked, List<WhenAsked> choices, String reason,
                    UUID baseQuoteId) {

        Conflict(int index, UUID designId, String designName, String where, UUID requestId, UUID quoteId,
                 String quoteNumber, int cartonsNow, int cartonsAsked, List<WhenAsked> choices, String reason) {
            this(index, designId, designName, where, requestId, quoteId, quoteNumber, cartonsNow, cartonsAsked,
                    choices, reason, null);
        }

        /** A design on deal {@code deal}, with its cartons there. */
        static Conflict onDeal(int index, UUID designId, String designName, ProjectDeals.Deal deal, int cartonsNow,
                               int cartonsAsked, List<WhenAsked> choices, String reason) {
            return new Conflict(index, designId, designName, whereOf(deal), null, shownQuoteId(deal),
                    shownQuoteNumber(deal), cartonsNow, cartonsAsked, choices, reason, baseQuoteIdOf(deal));
        }

        Map<String, Object> details() {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("index", index);
            details.put("designId", designId.toString());
            if (designName != null) {
                details.put("designName", designName);
            }
            details.put("where", where);
            if (requestId != null) {
                details.put("requestId", requestId.toString());
            }
            if (quoteId != null) {
                details.put("quoteId", quoteId.toString());
            }
            if (baseQuoteId != null) {
                details.put("baseQuoteId", baseQuoteId.toString());
            }
            if (quoteNumber != null) {
                details.put("quoteNumber", quoteNumber);
            }
            details.put("cartonsNow", cartonsNow);
            details.put("cartonsAsked", cartonsAsked);
            details.put("choices", choices.stream().map(Enum::name).toList());
            if (reason != null) {
                details.put("reason", reason);
            }
            return details;
        }
    }

    /**
     * The cartons each design asked takes on the open request of its address (flow audit 2026-12-03 §3.2), or a
     * refusal naming every design the customer must choose for first:
     * <ol>
     *   <li>already on that request ({@code onRequest}): the same cartons again, or REPLACE, take the cartons asked; ADD
     *       adds them ({@link QuoteRequestRules#askedAgain}); other cartons with no choice are a conflict, and SEPARATE
     *       is one too ({@code SAME_ADDRESS_HAS_ONE_REQUEST}) - that address has one open request (decision 9.2);</li>
     *   <li>on a deal of the project in progress - a quote, or an order whose contract nobody signed: no choice is a
     *       conflict, SEPARATE asks it on the request all the same (a quote of its own), REPLACE and ADD are a conflict
     *       ({@code USE_MERGE}: they are a merge into that quote, step 4's way) - except the very cartons every such
     *       deal has already, with no choice or REPLACE (audit round 2 Q12b): asked as it is quoted, the line changes
     *       nothing and is left out, as the same cartons asked again on the request are. Only when that leaves the ask
     *       with nothing at all - no line taken, none on the request - is it a conflict
     *       ({@code ALREADY_QUOTED_AS_ASKED}, SEPARATE the one choice): a request of no line is not opened;</li>
     *   <li>on a signed contract only, or nowhere: a new line, no question - a reorder (BR-23.5).</li>
     * </ol>
     *
     * @param requestId the open request of the address, null when none is open
     * @param field     where the lines sit in the body: {@code "lines["} or {@code "quoteRequest.lines["}
     * @throws BusinessException 409 {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} with {@code details.conflicts} and a
     *         field error on {@code <field>i].whenAlreadyAsked} per line; 400 for ADD over the cartons limit
     */
    private Map<UUID, Integer> resolveAsked(UUID projectId, UUID requestId, Map<UUID, Integer> onRequest,
                                            List<LineInput> asked, Map<UUID, String> names, String field) {
        List<UUID> fresh = asked.stream().map(LineInput::designId).filter(id -> !onRequest.containsKey(id)).toList();
        Map<UUID, List<DealOf>> quoted = fresh.isEmpty() ? Map.of()
                : dealsOf(fresh.stream().collect(Collectors.toMap(Function.identity(), id -> projectId)));
        List<Conflict> conflicts = new ArrayList<>();
        List<Conflict> quotedAsAsked = new ArrayList<>();
        Map<UUID, Integer> taken = new LinkedHashMap<>();
        for (int i = 0; i < asked.size(); i++) {
            LineInput line = asked.get(i);
            UUID id = line.designId();
            Integer now = onRequest.get(id);
            if (now != null) {
                List<WhenAsked> choices = QuoteRequestRules.choicesAgain(now, line.cartons());
                if (line.whenAlreadyAsked() == WhenAsked.SEPARATE) {
                    conflicts.add(new Conflict(i, id, names.get(id), "REQUEST", requestId, null, null, now,
                            line.cartons(), choices, "SAME_ADDRESS_HAS_ONE_REQUEST"));
                    continue;
                }
                Integer next = QuoteRequestRules.askedAgain(now, line.cartons(), line.whenAlreadyAsked(),
                        field + i + "].");
                if (next == null) {
                    conflicts.add(new Conflict(i, id, names.get(id), "REQUEST", requestId, null, null, now,
                            line.cartons(), choices, null));
                } else {
                    taken.put(id, next);
                }
                continue;
            }
            List<DealOf> live = quoted.getOrDefault(id, List.of()).stream()
                    .filter(found -> found.deal().stage() != ProjectDeals.Stage.SIGNED_CONTRACT).toList();
            if (!live.isEmpty() && (line.whenAlreadyAsked() == null || line.whenAlreadyAsked() == WhenAsked.REPLACE)
                    && live.stream().allMatch(found -> found.cartons() == line.cartons())) {
                for (DealOf found : live) {
                    quotedAsAsked.add(Conflict.onDeal(i, id, names.get(id), found.deal(), found.cartons(),
                            line.cartons(), List.of(WhenAsked.SEPARATE), "ALREADY_QUOTED_AS_ASKED"));
                }
                continue;
            }
            if (!live.isEmpty() && line.whenAlreadyAsked() != WhenAsked.SEPARATE) {
                String reason = line.whenAlreadyAsked() == null ? null : "USE_MERGE";
                for (DealOf found : live) {
                    conflicts.add(Conflict.onDeal(i, id, names.get(id), found.deal(), found.cartons(),
                            line.cartons(), List.of(WhenAsked.SEPARATE), reason));
                }
                continue;
            }
            taken.put(id, line.cartons());
        }
        if (conflicts.isEmpty() && taken.isEmpty() && onRequest.isEmpty()) {
            conflicts.addAll(quotedAsAsked);
        }
        if (!conflicts.isEmpty()) {
            List<FieldError> faults = conflicts.stream().map(Conflict::index).distinct().map(i -> FieldError.localized(
                    field + i + "].whenAlreadyAsked", "This design is already asked or quoted; choose what to do",
                    "AlreadyAsked", "refusal.quoteRequest.designAlreadyAsked",
                    Objects.toString(names.get(asked.get(i).designId()), ""))).toList();
            throw new BusinessException(ErrorCode.QUOTE_REQUEST_DESIGN_ALREADY_ASKED, conflicts.size()
                    + " design(s) are already asked or quoted; choose what to do with each", faults,
                    Map.of("conflicts", conflicts.stream().map(Conflict::details).toList()),
                    "refusal.quoteRequest.designAlreadyAsked", conflicts.stream().map(Conflict::designName)
                    .filter(Objects::nonNull).distinct().collect(Collectors.joining(", ")));
        }
        return taken;
    }

    /** A deal naming a design, and the design's cartons on it. */
    private record DealOf(ProjectDeals.Deal deal, int cartons) {
    }

    /**
     * The deals in progress - quotes, orders, signed contracts - naming each design, through every SKU any snapshot of
     * it was issued ({@code designs}: design to its project; a deal of another project does not count). Empty when the
     * order module is absent.
     */
    private Map<UUID, List<DealOf>> dealsOf(Map<UUID, UUID> designs) {
        ProjectDeals source = deals.getIfAvailable();
        if (source == null || designs.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Set<String>> skus = skusOfDesigns(designs.keySet());
        if (skus.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<ProjectDeals.Deal>> live = source.liveDeals(skus.keySet().stream().map(designs::get)
                .collect(Collectors.toSet()), clock.instant());
        Map<UUID, List<DealOf>> found = new HashMap<>();
        skus.forEach((design, codes) -> live.getOrDefault(designs.get(design), List.of()).forEach(deal -> {
            List<ProjectDeals.DealLine> naming = deal.lines().stream().filter(l -> codes.contains(l.sku())).toList();
            if (!naming.isEmpty()) {
                found.computeIfAbsent(design, k -> new ArrayList<>()).add(new DealOf(deal,
                        naming.stream().mapToInt(ProjectDeals.DealLine::cartons).sum()));
            }
        }));
        return found;
    }

    /** {@link #dealsOf} as the views show it. */
    private Map<UUID, List<AlreadyOn>> alreadyQuoted(Map<UUID, UUID> designs) {
        Map<UUID, List<AlreadyOn>> where = new HashMap<>();
        dealsOf(designs).forEach((design, found) -> where.put(design, found.stream().map(d -> new AlreadyOn(
                whereOf(d.deal()), null, shownQuoteId(d.deal()), shownQuoteNumber(d.deal()), d.cartons(),
                baseQuoteIdOf(d.deal()))).toList()));
        return where;
    }

    /** Every customer SKU issued for each design, through all its snapshots. */
    private Map<UUID, Set<String>> skusOfDesigns(Collection<UUID> designIds) {
        List<DesignSnapshotJpaRepository.SnapshotOf> all = snapshots.allSnapshotsOf(designIds);
        if (all.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CustomerSku> bySnapshot = customerSkus.ofSnapshots(all.stream()
                .map(DesignSnapshotJpaRepository.SnapshotOf::getId).toList());
        Map<UUID, Set<String>> skus = new HashMap<>();
        all.forEach(snapshot -> {
            CustomerSku sku = bySnapshot.get(snapshot.getId());
            if (sku != null) {
                skus.computeIfAbsent(snapshot.getDraftId(), k -> new HashSet<>()).add(sku.sku());
            }
        });
        return skus;
    }

    /**
     * The quote a deal is shown by: an unsigned order's open supplementary quote (null while it has none), else the
     * quote itself.
     */
    static UUID shownQuoteId(ProjectDeals.Deal deal) {
        return deal.stage() == ProjectDeals.Stage.UNSIGNED_ORDER ? deal.supplementQuoteId() : deal.quoteId();
    }

    /** An unsigned order's base quote - what a merge ask names and versions; null for any other deal. */
    static UUID baseQuoteIdOf(ProjectDeals.Deal deal) {
        return deal.stage() == ProjectDeals.Stage.UNSIGNED_ORDER ? deal.quoteId() : null;
    }

    static String whereOf(ProjectDeals.Deal deal) {
        return switch (deal.stage()) {
            case OPEN_QUOTE -> "QUOTE";
            case PRICING -> "PRICING";
            case UNSIGNED_ORDER -> "SUPPLEMENT";
            case SIGNED_CONTRACT -> "SIGNED_CONTRACT";
        };
    }

    /**
     * The number the customer knows the deal by: the order's once there is one, else the quote's once it was sent; a
     * quote never sent is Sales' working copy and has none to show.
     */
    static String shownQuoteNumber(ProjectDeals.Deal deal) {
        if (deal.orderNumber() != null) {
            return deal.orderNumber();
        }
        return deal.sentEver() ? deal.quoteNumber() : null;
    }
}
