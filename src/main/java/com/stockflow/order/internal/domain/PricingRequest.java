package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * What Sales confirmed a customer asked to be priced (quote rework 18/12; THIET-KE-BE §1.1, D1 ... D15): lines of the
 * customer's own SKUs in cartons, the delivery batches and each line's cartons in each, the delivery address. Creating
 * it is confirming it (D1), and what it asks never changes again: a change is a {@link #revise revision} - same number,
 * the next revision number - that supersedes it.
 *
 * <pre>
 *   create ──► AWAITING_ROUTE ──lockRoute──► AWAITING_COST ──enterCosts / reuseCosts──► COSTED ──quoted──► QUOTED
 *                   │                          │      └─correctRoute (D14)                 ▲          │
 *                   └─returnToSales(ROUTING)   └─returnToSales(COSTING)                    └──────────┘ quote cancelled unsent
 *                               ▼                         ▼
 *                            RETURNED ◄────────────────────
 *   cancel: AWAITING_ROUTE | AWAITING_COST | COSTED | RETURNED ──► CANCELLED
 *   revise: AWAITING_ROUTE | AWAITING_COST | COSTED | RETURNED | QUOTED (its quote still a draft) ──► SUPERSEDED
 * </pre>
 *
 * <p>The route (warehouse, a producer per line) is a list of append-only versions ({@link PricingRoute}); the current
 * one is the newest. A costed request's route changes only by a {@link RouteChangeRequest} ({@link #changeRoute}),
 * under the same status.</p>
 *
 * <p>Pure: no Spring, no JPA. It refuses with the error codes of THIET-KE-BE §6 and leaves the facts it cannot know -
 * whether a warehouse is active, whether a producer prints a method - to its caller ({@link RouteFacts}). Events are
 * the services' to publish. The database states the same rules again: {@code ck_pricing_request_*},
 * {@code tg_pricing_request_transition} with {@code pricing_request_status_transition}, {@code tg_pricing_request_frozen},
 * {@code uk_pricing_request_live_revision}, {@code tg_pricing_request_route_*} (V20270421000100).</p>
 */
public final class PricingRequest {

    /** Longest reason or note ({@code varchar(500)}). */
    public static final int MAX_REASON = 500;
    /** Longest note Sales or the coordinator give with the request or its route ({@code varchar(1000)}). */
    public static final int MAX_NOTE = 1000;
    /** The working hours of one policy day, as the per-SKU cost requests of before counted them. */
    public static final int POLICY_HOURS_PER_DAY = 8;

    private static final DateTimeFormatter NUMBER_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** The step a request waits in: the coordinator's routing or the Accountant's costing. */
    public enum Step { ROUTING, COSTING }

    /** What Sales confirm. */
    public record Draft(UUID customerId, UUID projectId, PricingRequestSource source, UUID sourceQuoteRequestId,
                        UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId, int batchCount,
                        LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates, PricingDeliveryAddress address,
                        String salesNote, List<LineDraft> lines, UUID confirmedBy, String belowMoqNote,
                        List<String> belowMoqSkus) {

        public Draft {
            deliveryDates = deliveryDates == null ? List.of() : List.copyOf(deliveryDates);
            lines = lines == null ? List.of() : List.copyOf(lines);
            belowMoqSkus = belowMoqSkus == null ? List.of() : List.copyOf(belowMoqSkus);
        }

        /** A draft with no line below its SKU's MOQ and no note about it. */
        public Draft(UUID customerId, UUID projectId, PricingRequestSource source, UUID sourceQuoteRequestId,
                     UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId, int batchCount,
                     LocalDate requestedDeliveryDate, List<LocalDate> deliveryDates, PricingDeliveryAddress address,
                     String salesNote, List<LineDraft> lines, UUID confirmedBy) {
            this(customerId, projectId, source, sourceQuoteRequestId, requotedFromQuoteId, requotedFromOrderId,
                    amendsOrderId, batchCount, requestedDeliveryDate, deliveryDates, address, salesNote, lines,
                    confirmedBy, null, List.of());
        }
    }

    /** One line Sales confirm; its number is its position. */
    public record LineDraft(UUID id, UUID customerSkuId, String sku, UUID designSnapshotId, UUID designId,
                            UUID uomConversionId, int unitsPerCarton, int cartons, List<Integer> batchCartons,
                            UUID amendsOrderLineId) {
    }

    /**
     * What a route lock needs to know and only the caller can read: whether the warehouse is ACTIVE, the warehouse a
     * supplement must ship from (the base order's; null for any other source), each named producer's state, and the
     * lines whose producer does not print the method of their design ({@code ProducerPrintCapability}).
     */
    public record RouteFacts(boolean warehouseActive, UUID requiredWarehouseId, Map<UUID, ProducerFacts> producers,
                             List<Unprintable> unprintable) {

        public RouteFacts {
            producers = Map.copyOf(producers);
            unprintable = unprintable == null ? List.of() : List.copyOf(unprintable);
        }
    }

    /** A producer as a route reads it: whether it takes work, and whether it has an address to price freight from. */
    public record ProducerFacts(boolean active, boolean hasAddress) {
    }

    /** A line whose producer does not print its method. */
    public record Unprintable(UUID lineId, UUID producerId, String methodCode) {
    }

    /** The cost of one line the Accountant enters: a unit cost, freight included. */
    public record LineCost(UUID lineId, BigDecimal unitCost) {
    }

    private final UUID id;
    private final String requestNumber;
    private final int revisionNo;
    private final UUID rootId;
    private final UUID revisionOfId;
    private final UUID customerId;
    private final UUID projectId;
    private final PricingRequestSource source;
    private final UUID sourceQuoteRequestId;
    private final UUID requotedFromQuoteId;
    private final UUID requotedFromOrderId;
    private final UUID amendsOrderId;
    private PricingRequestStatus status;
    private final int batchCount;
    private final LocalDate requestedDeliveryDate;
    private final List<LocalDate> deliveryDates;
    private final PricingDeliveryAddress address;
    private final String salesNote;
    /** Why Sales send a line below its SKU's MOQ (owner 18/12/2026); null when none is. */
    private final String belowMoqNote;
    private final UUID confirmedBy;
    private final Instant confirmedAt;
    private final List<PricingRequestLine> lines;
    private final List<PricingRoute> routes;
    private String fingerprint;
    private final Instant routeDueAt;
    private Instant routeRemindedAt;
    private Instant routeOverdueNotifiedAt;
    private Instant costDueAt;
    private Instant costRemindedAt;
    private Instant costOverdueNotifiedAt;
    private Instant costedAt;
    private UUID costedBy;
    private UUID costsReusedFromId;
    private Instant quotedAt;
    private Instant returnedAt;
    private UUID returnedBy;
    private Step returnedFrom;
    private String returnReason;
    private Instant cancelledAt;
    private UUID cancelledBy;
    private String cancelReason;
    private Instant supersededAt;
    private UUID supersededById;
    /** Why Sales sent this revision (revision 2 on); null on the first. */
    private final String revisionReason;
    private final long version;

    /** Rehydration of a stored request: every rule was checked when it was written, the database holds it to them. */
    public PricingRequest(UUID id, String requestNumber, int revisionNo, UUID rootId, UUID revisionOfId,
                          UUID customerId, UUID projectId, PricingRequestSource source, UUID sourceQuoteRequestId,
                          UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId,
                          PricingRequestStatus status, int batchCount, LocalDate requestedDeliveryDate,
                          List<LocalDate> deliveryDates, PricingDeliveryAddress address, String salesNote,
                          String belowMoqNote, UUID confirmedBy, Instant confirmedAt, List<PricingRequestLine> lines,
                          List<PricingRoute> routes, String fingerprint, Instant routeDueAt, Instant routeRemindedAt,
                          Instant routeOverdueNotifiedAt, Instant costDueAt, Instant costRemindedAt,
                          Instant costOverdueNotifiedAt, Instant costedAt, UUID costedBy, UUID costsReusedFromId,
                          Instant quotedAt, Instant returnedAt, UUID returnedBy, Step returnedFrom,
                          String returnReason, Instant cancelledAt, UUID cancelledBy, String cancelReason,
                          Instant supersededAt, UUID supersededById, String revisionReason, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.requestNumber = Objects.requireNonNull(requestNumber, "requestNumber");
        this.revisionNo = revisionNo;
        this.rootId = Objects.requireNonNull(rootId, "rootId");
        this.revisionOfId = revisionOfId;
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.projectId = projectId;
        this.source = Objects.requireNonNull(source, "source");
        this.sourceQuoteRequestId = sourceQuoteRequestId;
        this.requotedFromQuoteId = requotedFromQuoteId;
        this.requotedFromOrderId = requotedFromOrderId;
        this.amendsOrderId = amendsOrderId;
        this.status = Objects.requireNonNull(status, "status");
        this.batchCount = batchCount;
        this.requestedDeliveryDate = requestedDeliveryDate;
        this.deliveryDates = deliveryDates == null ? List.of() : List.copyOf(deliveryDates);
        this.address = Objects.requireNonNull(address, "address");
        this.salesNote = salesNote;
        this.belowMoqNote = belowMoqNote;
        this.confirmedBy = Objects.requireNonNull(confirmedBy, "confirmedBy");
        this.confirmedAt = Objects.requireNonNull(confirmedAt, "confirmedAt");
        this.lines = lines.stream().sorted(java.util.Comparator.comparingInt(PricingRequestLine::lineNo)).toList();
        this.routes = new ArrayList<>(routes.stream()
                .sorted(java.util.Comparator.comparingInt(PricingRoute::routeNo)).toList());
        this.fingerprint = fingerprint;
        this.routeDueAt = Objects.requireNonNull(routeDueAt, "routeDueAt");
        this.routeRemindedAt = routeRemindedAt;
        this.routeOverdueNotifiedAt = routeOverdueNotifiedAt;
        this.costDueAt = costDueAt;
        this.costRemindedAt = costRemindedAt;
        this.costOverdueNotifiedAt = costOverdueNotifiedAt;
        this.costedAt = costedAt;
        this.costedBy = costedBy;
        this.costsReusedFromId = costsReusedFromId;
        this.quotedAt = quotedAt;
        this.returnedAt = returnedAt;
        this.returnedBy = returnedBy;
        this.returnedFrom = returnedFrom;
        this.returnReason = returnReason;
        this.cancelledAt = cancelledAt;
        this.cancelledBy = cancelledBy;
        this.cancelReason = cancelReason;
        this.supersededAt = supersededAt;
        this.supersededById = supersededById;
        this.revisionReason = revisionReason;
        this.version = version;
    }

    // ------------------------------------------------------------------------------------------------ creation

    /**
     * A request Sales confirm (D1): AWAITING_ROUTE, the routing step due {@code routeDueHours} working hours on.
     *
     * @param requestNumber its number ({@link #number}); the first revision of a root
     * @throws BusinessException {@code PRICING_REQUEST_LINES_INVALID} (no line, a SKU twice, cartons below 1, a carton
     *         of 1 piece), {@code PRICING_REQUEST_BATCHES_INVALID} (DeliveryBatchSplit's rules, the delivery dates),
     *         {@code VALIDATION_FAILED} for a note over {@value #MAX_NOTE} characters
     */
    public static PricingRequest create(UUID id, String requestNumber, Draft draft, BusinessHours calendar,
                                        int routeDueHours, Instant at) {
        return born(id, requestNumber, 1, id, null, draft, null, calendar, routeDueHours, at);
    }

    /**
     * A revision of this request (Sales change what the customer asked): a new request of the same root and number,
     * the next revision number, AWAITING_ROUTE again; this one is SUPERSEDED by it. A revision keeps the source (and
     * what it names) or is a MERGE, absorbing another design request into the deal.
     *
     * @param quoteStillDraft for a QUOTED request: whether its live quote is still DRAFT or CHANGES_REQUESTED - a quote
     *                        sent, accepted or converted is withdrawn, supplemented or requoted instead
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} once cancelled or superseded;
     *         {@code PRICING_REQUEST_REVISION_NOT_ALLOWED} for a QUOTED request whose quote left draft; as {@link #create}
     */
    public PricingRequest revise(UUID newId, Draft draft, String reason, boolean quoteStillDraft,
                                 BusinessHours calendar, int routeDueHours, Instant at) {
        if (status.ended()) {
            throw stateInvalid("revised");
        }
        if (status == PricingRequestStatus.QUOTED && !quoteStillDraft) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_REVISION_NOT_ALLOWED, "Pricing request "
                    + requestNumber + " was quoted and its quote left draft: withdraw it, supplement or requote",
                    List.of(), Map.<String, Object>of("status", status.name()));
        }
        if (!draft.customerId().equals(customerId)) {
            throw new IllegalArgumentException("a revision is of the same customer");
        }
        if (draft.source() != PricingRequestSource.MERGE && (draft.source() != source
                || !Objects.equals(draft.sourceQuoteRequestId(), sourceQuoteRequestId)
                || !Objects.equals(draft.requotedFromQuoteId(), requotedFromQuoteId)
                || !Objects.equals(draft.requotedFromOrderId(), requotedFromOrderId)
                || !Objects.equals(draft.amendsOrderId(), amendsOrderId))) {
            throw new IllegalArgumentException("a revision keeps the source of the request it revises, or merges");
        }
        String why = reason(reason, "revisionReason");
        PricingRequest revision = born(newId, requestNumber, revisionNo + 1, rootId, id, draft, why, calendar,
                routeDueHours, at);
        this.status = PricingRequestStatus.SUPERSEDED;
        this.supersededAt = at;
        this.supersededById = newId;
        return revision;
    }

    private static PricingRequest born(UUID id, String number, int revisionNo, UUID rootId, UUID revisionOfId,
                                       Draft draft, String revisionReason, BusinessHours calendar, int routeDueHours,
                                       Instant at) {
        Objects.requireNonNull(draft, "draft");
        Objects.requireNonNull(draft.customerId(), "customerId");
        Objects.requireNonNull(draft.source(), "source");
        Objects.requireNonNull(draft.address(), "address");
        Objects.requireNonNull(draft.confirmedBy(), "confirmedBy");
        requireSourceShape(draft);
        if (draft.batchCount() < 1 || draft.batchCount() > DeliveryBatchSplit.MAX_BATCHES) {
            throw refused(ErrorCode.PRICING_REQUEST_BATCHES_INVALID, "batchCount",
                    "A request is delivered in 1 to " + DeliveryBatchSplit.MAX_BATCHES + " batches");
        }
        List<PricingRequestLine> lines = lines(draft);
        requireDates(draft);
        String note = text(draft.salesNote(), MAX_NOTE, "salesNote");
        String belowMoq = belowMoqNote(draft);
        return new PricingRequest(id, number, revisionNo, rootId, revisionOfId, draft.customerId(), draft.projectId(),
                draft.source(), draft.sourceQuoteRequestId(), draft.requotedFromQuoteId(), draft.requotedFromOrderId(),
                draft.amendsOrderId(), PricingRequestStatus.AWAITING_ROUTE, draft.batchCount(),
                draft.requestedDeliveryDate(), draft.deliveryDates(), draft.address(), note, belowMoq, draft.confirmedBy(), at,
                lines, List.of(), null, stepDue(calendar, at, routeDueHours), null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, revisionReason, 0);
    }

    private static void requireSourceShape(Draft d) {
        boolean ok = switch (d.source()) {
            case QUOTE_REQUEST, MERGE -> d.sourceQuoteRequestId() != null && d.requotedFromQuoteId() == null
                    && d.requotedFromOrderId() == null && d.amendsOrderId() == null;
            case REQUOTE -> d.sourceQuoteRequestId() == null && d.amendsOrderId() == null
                    && (d.requotedFromQuoteId() == null) != (d.requotedFromOrderId() == null);
            case SUPPLEMENT -> d.amendsOrderId() != null && d.sourceQuoteRequestId() == null
                    && d.requotedFromQuoteId() == null && d.requotedFromOrderId() == null;
            // A quote is of one design project (Quote.draft), and a reorder has no design request to name it: Sales'
            // confirmation resolves it from the lines' SKUs, so a reorder without one cannot be drawn into a quote.
            case REORDER -> d.sourceQuoteRequestId() == null && d.requotedFromQuoteId() == null
                    && d.requotedFromOrderId() == null && d.amendsOrderId() == null && d.projectId() != null;
        };
        if (!ok) {
            throw new IllegalArgumentException("a " + d.source() + " request does not name these sources");
        }
        if (d.source() != PricingRequestSource.SUPPLEMENT
                && d.lines().stream().anyMatch(l -> l.amendsOrderLineId() != null)) {
            throw new IllegalArgumentException("only a supplement's line changes an order line");
        }
    }

    private static List<PricingRequestLine> lines(Draft draft) {
        if (draft.lines().isEmpty()) {
            throw refused(ErrorCode.PRICING_REQUEST_LINES_INVALID, "lines", "A pricing request has a line");
        }
        List<FieldError> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<DeliveryBatchSplit.LineSplit> splits = new ArrayList<>();
        List<PricingRequestLine> lines = new ArrayList<>();
        for (int i = 0; i < draft.lines().size(); i++) {
            LineDraft line = draft.lines().get(i);
            String field = "lines[" + i + "]";
            if (line.sku() == null || line.customerSkuId() == null || line.designSnapshotId() == null
                    || line.uomConversionId() == null || line.id() == null) {
                throw new IllegalArgumentException("line " + (i + 1) + " misses its SKU, design or carton");
            }
            if (!seen.add(line.sku())) {
                errors.add(FieldError.of(field + ".sku", "SKU " + line.sku() + " is on the request twice"));
            }
            if (line.cartons() < 1 || line.cartons() > CostBreak.MAX_CARTONS) {
                errors.add(FieldError.of(field + ".cartons", "Line " + (i + 1) + ": 1 to " + CostBreak.MAX_CARTONS
                        + " cartons"));
            }
            if (line.unitsPerCarton() < 2) {
                errors.add(FieldError.of(field + ".unitsPerCarton", "Line " + (i + 1)
                        + ": a carton holds more than one piece"));
            }
            splits.add(new DeliveryBatchSplit.LineSplit(i, i + 1, line.cartons(), line.batchCartons()));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_LINES_INVALID, errors.getFirst().message(), errors);
        }
        List<FieldError> batchErrors = DeliveryBatchSplit.problems(splits, draft.batchCount());
        if (!batchErrors.isEmpty()) {
            FieldError first = batchErrors.getFirst();
            throw new BusinessException(ErrorCode.PRICING_REQUEST_BATCHES_INVALID, first.message(), batchErrors,
                    Map.of(), first.messageKey(), first.messageArguments().toArray());
        }
        for (int i = 0; i < draft.lines().size(); i++) {
            LineDraft line = draft.lines().get(i);
            lines.add(new PricingRequestLine(line.id(), i + 1, line.customerSkuId(), line.sku(),
                    line.designSnapshotId(), line.designId(), line.uomConversionId(), line.unitsPerCarton(),
                    line.cartons(), line.batchCartons(), line.amendsOrderLineId()));
        }
        return List.copyOf(lines);
    }

    /**
     * The delivery dates, when given: at most one per batch, ascending, each once, the first the requested delivery
     * date ({@code ck_pricing_request_dates}, as a quote's).
     */
    private static void requireDates(Draft draft) {
        // Draft took the dates with List.copyOf, which refuses a null one: there is none to look for here, and
        // contains(null) on that immutable list would throw instead of answering.
        List<LocalDate> dates = draft.deliveryDates();
        if (dates.isEmpty()) {
            return;
        }
        if (dates.size() > draft.batchCount()) {
            throw refused(ErrorCode.PRICING_REQUEST_BATCHES_INVALID, "deliveryDates",
                    "At most one delivery date per batch");
        }
        for (int k = 1; k < dates.size(); k++) {
            if (!dates.get(k).isAfter(dates.get(k - 1))) {
                throw refused(ErrorCode.PRICING_REQUEST_BATCHES_INVALID, "deliveryDates",
                        "The delivery dates go up, each once");
            }
        }
        if (!dates.getFirst().equals(draft.requestedDeliveryDate())) {
            throw refused(ErrorCode.PRICING_REQUEST_BATCHES_INVALID, "deliveryDates",
                    "The first delivery date is the requested delivery date");
        }
    }

    /** {@code YCG-<yyyymmdd>-<nnnn>}: the number of a request confirmed on {@code day}, {@code sequence} its draw. */
    public static String number(LocalDate day, long sequence) {
        if (sequence < 1) {
            throw new IllegalArgumentException("a number's sequence starts at 1");
        }
        return "YCG-" + NUMBER_DAY.format(day) + "-" + String.format("%04d", sequence);
    }

    // ------------------------------------------------------------------------------------------------ routing

    /**
     * The coordinator locks the route (D5): the warehouse and a producer per line, version 1 (INITIAL). AWAITING_COST,
     * the costing step due {@code costDueHours} working hours from now.
     *
     * @param producerByLine line id to producer id, every line
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} unless AWAITING_ROUTE; as {@link #requireRoute}
     */
    public PricingRoute lockRoute(UUID routeId, UUID warehouseId, String productionNote, Map<UUID, UUID> producerByLine,
                                  RouteFacts facts, UUID by, BusinessHours calendar, int costDueHours, Instant at) {
        requireStatus("routed", PricingRequestStatus.AWAITING_ROUTE);
        PricingRoute route = newRoute(routeId, warehouseId, productionNote, producerByLine, facts,
                PricingRoute.Cause.INITIAL, null, by, at);
        this.status = PricingRequestStatus.AWAITING_COST;
        this.costDueAt = stepDue(calendar, at, costDueHours);
        return route;
    }

    /**
     * The coordinator corrects the route before any cost (D14): a new version (CORRECTION); the costing step's due time
     * counts from the correction and its notices are sent again.
     *
     * @throws BusinessException {@code PRICING_ROUTE_ALREADY_COSTED} once costed (a costed route changes by a route
     *         change request); {@code PRICING_REQUEST_STATE_INVALID} unless AWAITING_COST; as {@link #requireRoute}
     */
    public PricingRoute correctRoute(UUID routeId, UUID warehouseId, String productionNote,
                                     Map<UUID, UUID> producerByLine, RouteFacts facts, UUID by, BusinessHours calendar,
                                     int costDueHours, Instant at) {
        if (status == PricingRequestStatus.COSTED || status == PricingRequestStatus.QUOTED) {
            throw new BusinessException(ErrorCode.PRICING_ROUTE_ALREADY_COSTED, "Pricing request " + requestNumber
                    + " is costed: its route changes by a route change request", List.of(),
                    Map.<String, Object>of("status", status.name()));
        }
        requireStatus("re-routed", PricingRequestStatus.AWAITING_COST);
        PricingRoute route = newRoute(routeId, warehouseId, productionNote, producerByLine, facts,
                PricingRoute.Cause.CORRECTION, null, by, at);
        this.costDueAt = stepDue(calendar, at, costDueHours);
        this.costRemindedAt = null;
        this.costOverdueNotifiedAt = null;
        return route;
    }

    /**
     * An applied route change (THIET-KE-BE §1.3): a new version (CHANGE) with the change's warehouse (or the current
     * one) and the current producers overridden by the change's lines. The status does not move: the route change
     * request carries the new costs, which the caller writes as ROUTE_CHANGE sheets.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_ALLOWED} unless COSTED or QUOTED; as {@link #requireRoute}
     */
    public PricingRoute changeRoute(UUID routeId, RouteChangeRequest change, RouteFacts facts, UUID by, Instant at) {
        if (status != PricingRequestStatus.COSTED && status != PricingRequestStatus.QUOTED) {
            throw RouteChangeRequest.notAllowed("NOT_COSTED", "Pricing request " + requestNumber + " is " + status);
        }
        if (!change.pricingRequestId().equals(id)) {
            throw new IllegalArgumentException("route change " + change.id() + " is of another request");
        }
        PricingRoute current = currentRoute().orElseThrow();
        Map<UUID, UUID> producers = new HashMap<>(current.producers());
        change.lines().stream().filter(l -> l.producerId() != null)
                .forEach(l -> producers.put(l.pricingRequestLineId(), l.producerId()));
        UUID warehouse = change.warehouseId() == null ? current.warehouseId() : change.warehouseId();
        return newRoute(routeId, warehouse, current.productionNote(), producers, facts, PricingRoute.Cause.CHANGE,
                change.id(), by, at);
    }

    private PricingRoute newRoute(UUID routeId, UUID warehouseId, String productionNote,
                                  Map<UUID, UUID> producerByLine, RouteFacts facts, PricingRoute.Cause cause,
                                  UUID changeId, UUID by, Instant at) {
        Objects.requireNonNull(warehouseId, "warehouseId");
        Objects.requireNonNull(by, "by");
        requireRoute(warehouseId, producerByLine, facts);
        String note = text(productionNote, MAX_NOTE, "productionNote");
        List<PricingRoute.RouteLine> routeLines = lines.stream()
                .map(l -> new PricingRoute.RouteLine(l.id(), producerByLine.get(l.id()))).toList();
        PricingRoute route = new PricingRoute(routeId, routes.size() + 1, warehouseId, note, cause, changeId, by, at,
                routeLines);
        routes.add(route);
        this.fingerprint = PricingFingerprint.of(lines, batchCount, address, warehouseId, route.producers());
        return route;
    }

    /**
     * A route the request may take: every line has a producer, the warehouse is ACTIVE (and the base order's for a
     * supplement), every producer is ACTIVE with an address and prints its lines' method.
     *
     * @throws BusinessException {@code PRICING_ROUTE_INCOMPLETE} (field errors {@code lines[i].producerId}),
     *         {@code PRICING_ROUTE_WAREHOUSE_INVALID} ({@code details.reason} INACTIVE / SUPPLEMENT_WAREHOUSE_FIXED),
     *         {@code PRICING_ROUTE_PRODUCER_INVALID} ({@code details.reason} INACTIVE / NO_ADDRESS,
     *         {@code details.producerId}), {@code PRICING_ROUTE_PRODUCER_CANNOT_PRINT} ({@code details.lines})
     */
    private void requireRoute(UUID warehouseId, Map<UUID, UUID> producerByLine, RouteFacts facts) {
        Objects.requireNonNull(facts, "facts");
        List<FieldError> missing = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (producerByLine.get(lines.get(i).id()) == null) {
                missing.add(FieldError.of("lines[" + i + "].producerId", "Line " + lines.get(i).lineNo()
                        + " (" + lines.get(i).sku() + ") has no producer"));
            }
        }
        Set<UUID> lineIds = new HashSet<>(lines.stream().map(PricingRequestLine::id).toList());
        if (!lineIds.containsAll(producerByLine.keySet())) {
            throw new IllegalArgumentException("a producer named for a line not of request " + requestNumber);
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_ROUTE_INCOMPLETE, missing.getFirst().message(), missing);
        }
        if (!facts.warehouseActive()) {
            throw new BusinessException(ErrorCode.PRICING_ROUTE_WAREHOUSE_INVALID, "Warehouse " + warehouseId
                    + " is not active", List.of(), Map.<String, Object>of("reason", "INACTIVE"));
        }
        if (facts.requiredWarehouseId() != null && !facts.requiredWarehouseId().equals(warehouseId)) {
            throw new BusinessException(ErrorCode.PRICING_ROUTE_WAREHOUSE_INVALID, "A supplement ships from the "
                    + "warehouse of the order it amends", List.of(), Map.<String, Object>of(
                            "reason", "SUPPLEMENT_WAREHOUSE_FIXED", "warehouseId", facts.requiredWarehouseId().toString()));
        }
        for (UUID producer : new java.util.TreeSet<>(producerByLine.values())) {
            ProducerFacts producerFacts = facts.producers().get(producer);
            if (producerFacts == null || !producerFacts.active()) {
                throw new BusinessException(ErrorCode.PRICING_ROUTE_PRODUCER_INVALID, "Producer " + producer
                        + " is not active", List.of(), Map.<String, Object>of("reason", "INACTIVE",
                                "producerId", producer.toString()));
            }
            if (!producerFacts.hasAddress()) {
                throw new BusinessException(ErrorCode.PRICING_ROUTE_PRODUCER_INVALID, "Producer " + producer
                        + " has no address to price the freight from", List.of(), Map.<String, Object>of(
                                "reason", "NO_ADDRESS", "producerId", producer.toString()));
            }
        }
        List<Unprintable> unprintable = facts.unprintable().stream()
                .filter(u -> u.producerId().equals(producerByLine.get(u.lineId()))).toList();
        if (!unprintable.isEmpty()) {
            List<Map<String, Object>> detail = unprintable.stream().map(u -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("lineId", u.lineId().toString());
                row.put("producerId", u.producerId().toString());
                row.put("methodCode", u.methodCode());
                return row;
            }).toList();
            throw new BusinessException(ErrorCode.PRICING_ROUTE_PRODUCER_CANNOT_PRINT, unprintable.size()
                    + " line(s) go to a producer that does not print their method", List.of(),
                    Map.<String, Object>of("lines", detail));
        }
    }

    // ------------------------------------------------------------------------------------------------ costing

    /**
     * The Accountant costs every line (D3): one unit cost each, freight included, valid from today to
     * {@code validUntil}; the sheets returned are the caller's to write ({@link CostSheet#enterForRequest}). COSTED.
     *
     * @param sheetIds draws the new sheets' ids
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} unless AWAITING_COST;
     *         {@code PRICING_COSTS_INCOMPLETE} for a line without a cost (field errors {@code lines[i].unitCost}); as
     *         {@link CostSheet#enterForRequest} for a cost or a validity
     */
    public List<CostSheet> enterCosts(Collection<LineCost> costs, LocalDate validUntil, String note,
                                      Supplier<UUID> sheetIds, UUID by, Instant at) {
        requireStatus("costed", PricingRequestStatus.AWAITING_COST);
        Objects.requireNonNull(by, "by");
        Map<UUID, BigDecimal> byLine = new HashMap<>();
        for (LineCost cost : costs) {
            if (cost.unitCost() != null) {
                byLine.put(cost.lineId(), cost.unitCost());
            }
        }
        List<FieldError> missing = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!byLine.containsKey(lines.get(i).id())) {
                missing.add(FieldError.of("lines[" + i + "].unitCost", "Line " + lines.get(i).lineNo() + " ("
                        + lines.get(i).sku() + ") has no unit cost"));
            }
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_COSTS_INCOMPLETE, missing.getFirst().message(), missing);
        }
        UUID routeId = currentRoute().orElseThrow().id();
        LocalDate today = BusinessCalendar.date(at);
        List<CostSheet> sheets = new ArrayList<>();
        for (PricingRequestLine line : lines) {
            CostSheet.Entry entry = new CostSheet.Entry(line.customerSkuId(), line.sku(), customerId, today,
                    validUntil, List.of(new CostBreak(CostSheet.REQUEST_BREAK, byLine.get(line.id()))), null, note, by,
                    at);
            sheets.add(CostSheet.enterForRequest(sheetIds.get(), entry, id, routeId));
        }
        this.status = PricingRequestStatus.COSTED;
        this.costedAt = at;
        this.costedBy = by;
        return List.copyOf(sheets);
    }

    /**
     * The costs of {@code earlier}, an earlier request of the customer with this request's fingerprint, taken over (D13):
     * each line's sheet in force copied as REUSED, nobody's entry. COSTED, naming {@code earlier}. Whether {@code earlier}
     * qualifies is {@link #canReuse}.
     *
     * @param earlierSheets the earlier request's sheets in force, one per SKU of this request
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} unless AWAITING_COST
     * @throws IllegalArgumentException an {@code earlier} that does not qualify, or a SKU without its sheet
     */
    public List<CostSheet> reuseCosts(PricingRequest earlier, Collection<CostSheet> earlierSheets,
                                      Supplier<UUID> sheetIds, Instant at) {
        requireStatus("costed", PricingRequestStatus.AWAITING_COST);
        if (!canReuse(earlier, earlierSheets, BusinessCalendar.date(at))) {
            throw new IllegalArgumentException("pricing request " + earlier.requestNumber + " has no costs to reuse "
                    + "for " + requestNumber);
        }
        Map<String, CostSheet> bySku = new HashMap<>();
        earlierSheets.forEach(s -> bySku.put(s.sku(), s));
        UUID routeId = currentRoute().orElseThrow().id();
        List<CostSheet> sheets = lines.stream()
                .map(line -> bySku.get(line.sku()).reusedFor(sheetIds.get(), id, routeId, at)).toList();
        this.status = PricingRequestStatus.COSTED;
        this.costedAt = at;
        this.costedBy = null;
        this.costsReusedFromId = earlier.id;
        return sheets;
    }

    /**
     * Whether this request may take {@code earlier}'s costs on {@code day}: another request of the same customer, routed,
     * with the same fingerprint, and a sheet of it in force on that day for each SKU of this request.
     */
    public boolean canReuse(PricingRequest earlier, Collection<CostSheet> earlierSheets, LocalDate day) {
        if (earlier == null || earlier.id.equals(id) || !earlier.customerId.equals(customerId) || fingerprint == null
                || !fingerprint.equals(earlier.fingerprint)) {
            return false;
        }
        Map<String, CostSheet> bySku = new HashMap<>();
        for (CostSheet sheet : earlierSheets) {
            if (earlier.id.equals(sheet.pricingRequestId()) && sheet.isValidOn(day)) {
                bySku.put(sheet.sku(), sheet);
            }
        }
        return lines.stream().allMatch(line -> bySku.containsKey(line.sku()));
    }

    // ------------------------------------------------------------------------------------------------ the rest

    /**
     * Sent back to the Sales who confirmed it, with a reason: from routing by the coordinator, from costing by the
     * Accountant. Sales revise or cancel it.
     *
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} unless waiting in that step;
     *         {@code VALIDATION_FAILED} for a reason missing or over {@value #MAX_REASON} characters
     */
    public void returnToSales(Step from, String reason, UUID by, Instant at) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(by, "by");
        requireStatus("returned", from == Step.ROUTING ? PricingRequestStatus.AWAITING_ROUTE
                : PricingRequestStatus.AWAITING_COST);
        String why = reason(reason, "reason");
        this.status = PricingRequestStatus.RETURNED;
        this.returnedAt = at;
        this.returnedBy = by;
        this.returnedFrom = from;
        this.returnReason = why;
    }

    /**
     * Cancelled by Sales, with a reason. A quoted request is not cancelled: its quote is.
     *
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} once quoted, cancelled or superseded;
     *         {@code VALIDATION_FAILED} for a reason missing or over {@value #MAX_REASON} characters
     */
    public void cancel(String reason, UUID by, Instant at) {
        Objects.requireNonNull(by, "by");
        requireStatus("cancelled", PricingRequestStatus.AWAITING_ROUTE, PricingRequestStatus.AWAITING_COST,
                PricingRequestStatus.COSTED, PricingRequestStatus.RETURNED);
        String why = reason(reason, "reason");
        this.status = PricingRequestStatus.CANCELLED;
        this.cancelledAt = at;
        this.cancelledBy = by;
        this.cancelReason = why;
    }

    /**
     * Sales drew the quote from it.
     *
     * @throws BusinessException {@code PRICING_REQUEST_NOT_COSTED} unless COSTED ({@code details.status})
     */
    public void quoted(Instant at) {
        requireCosted();
        this.status = PricingRequestStatus.QUOTED;
        this.quotedAt = Objects.requireNonNull(at, "at");
    }

    /**
     * Its quote was cancelled before it was ever sent: Sales may draw another (QUOTED -> COSTED).
     *
     * @throws BusinessException {@code PRICING_REQUEST_STATE_INVALID} unless QUOTED
     */
    public void quoteWithdrawnUnsent() {
        requireStatus("given back by its quote", PricingRequestStatus.QUOTED);
        this.status = PricingRequestStatus.COSTED;
        this.quotedAt = null;
    }

    /**
     * Refuses a request not COSTED: a quote is drawn, rebased or supplemented only from a costed one.
     *
     * @throws BusinessException {@code PRICING_REQUEST_NOT_COSTED} ({@code details.status})
     */
    public void requireCosted() {
        if (status != PricingRequestStatus.COSTED) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_NOT_COSTED, "Pricing request " + requestNumber
                    + " is " + status, List.of(), Map.<String, Object>of("status", status.name()));
        }
    }

    // ------------------------------------------------------------------------------------------------ due times

    /**
     * When a step started at {@code from} is due: {@code policyHours} of the policy's working hours on {@code calendar},
     * each policy day of {@value #POLICY_HOURS_PER_DAY} hours one whole working day of the calendar - the rule the cost
     * requests of before had, kept here so it outlives them.
     */
    public static Instant stepDue(BusinessHours calendar, Instant from, int policyHours) {
        Objects.requireNonNull(calendar, "calendar");
        if (policyHours < 1) {
            throw new IllegalArgumentException("A step is due at least one working hour on");
        }
        Duration workingDay = Duration.between(calendar.opens(), calendar.closes());
        return calendar.plus(from, workingDay.multipliedBy(policyHours).dividedBy(POLICY_HOURS_PER_DAY));
    }

    /** The step it waits in, if any: ROUTING while AWAITING_ROUTE, COSTING while AWAITING_COST. */
    public Optional<Step> waitingStep() {
        return switch (status) {
            case AWAITING_ROUTE -> Optional.of(Step.ROUTING);
            case AWAITING_COST -> Optional.of(Step.COSTING);
            default -> Optional.empty();
        };
    }

    /** When the step it waits in is due; empty when it waits in none. */
    public Optional<Instant> dueAt() {
        return waitingStep().map(step -> step == Step.ROUTING ? routeDueAt : costDueAt);
    }

    /** Whether the step it waits in is due at {@code now}. */
    public boolean overdue(Instant now) {
        return dueAt().map(due -> !now.isBefore(due)).orElse(false);
    }

    /** Whether the reminder of the step it waits in is to be sent now: not overdue, within {@code lead}, unsent. */
    public boolean remindNow(Instant now, Duration lead) {
        Optional<Instant> due = dueAt();
        if (due.isEmpty() || overdue(now) || now.isBefore(due.get().minus(lead))) {
            return false;
        }
        return (waitingStep().get() == Step.ROUTING ? routeRemindedAt : costRemindedAt) == null;
    }

    /** Whether the overdue notice of the step it waits in is to be sent now: overdue and not told yet. */
    public boolean overdueNoticeNow(Instant now) {
        return overdue(now)
                && (waitingStep().get() == Step.ROUTING ? routeOverdueNotifiedAt : costOverdueNotifiedAt) == null;
    }

    /** The reminder of the step it waits in was sent - once. */
    public void markReminded(Instant at) {
        Step step = waitingStep().orElseThrow(() -> new IllegalStateException(requestNumber + " waits in no step"));
        if (step == Step.ROUTING) {
            requireUnset(routeRemindedAt, "reminded of its routing");
            this.routeRemindedAt = at;
        } else {
            requireUnset(costRemindedAt, "reminded of its costing");
            this.costRemindedAt = at;
        }
    }

    /** The overdue notice of the step it waits in was sent - once. */
    public void markOverdueNotified(Instant at) {
        Step step = waitingStep().orElseThrow(() -> new IllegalStateException(requestNumber + " waits in no step"));
        if (step == Step.ROUTING) {
            requireUnset(routeOverdueNotifiedAt, "told its routing is overdue");
            this.routeOverdueNotifiedAt = at;
        } else {
            requireUnset(costOverdueNotifiedAt, "told its costing is overdue");
            this.costOverdueNotifiedAt = at;
        }
    }

    private void requireUnset(Instant value, String what) {
        if (value != null) {
            throw new IllegalStateException("Pricing request " + requestNumber + " was " + what + " already");
        }
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private void requireStatus(String move, PricingRequestStatus... allowed) {
        for (PricingRequestStatus s : allowed) {
            if (status == s) {
                return;
            }
        }
        throw stateInvalid(move);
    }

    private BusinessException stateInvalid(String move) {
        return new BusinessException(ErrorCode.PRICING_REQUEST_STATE_INVALID, "Pricing request " + requestNumber
                + " is " + status + " and is not " + move + " now", List.of(),
                Map.<String, Object>of("status", status.name()));
    }

    private static String reason(String reason, String field) {
        String why = reason == null ? null : reason.strip();
        if (why == null || why.isEmpty() || why.length() > MAX_REASON) {
            throw refused(ErrorCode.VALIDATION_FAILED, field, "Say why, in 1 to " + MAX_REASON + " characters");
        }
        return why;
    }

    /**
     * Owner decision 18/12/2026: a line below its SKU's MOQ is not refused - Sales may have agreed a price for that
     * order - but it needs a note saying why ({@code belowMoqSkus}, the caller's reading of the catalogue). A note with
     * no such line is kept as written: it says nothing false.
     *
     * @throws BusinessException {@code PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED} (field {@code belowMoqNote}, the SKUs
     *         in details) for a line below its MOQ without a note; {@code VALIDATION_FAILED} for one over
     *         {@value #MAX_REASON} characters
     */
    private static String belowMoqNote(Draft draft) {
        String note = text(draft.belowMoqNote(), MAX_REASON, "belowMoqNote");
        if (note == null && !draft.belowMoqSkus().isEmpty()) {
            String message = "A line is below its SKU's minimum order quantity (" + String.join(", ",
                    draft.belowMoqSkus()) + "): say why in belowMoqNote";
            throw new BusinessException(ErrorCode.PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED, message,
                    List.of(new FieldError("belowMoqNote", message,
                            ErrorCode.PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED.name())),
                    Map.<String, Object>of("skus", draft.belowMoqSkus()));
        }
        return note;
    }

    private static String text(String value, int max, String field) {
        String trimmed = value == null || value.isBlank() ? null : value.strip();
        if (trimmed != null && trimmed.length() > max) {
            throw refused(ErrorCode.VALIDATION_FAILED, field, field + " is at most " + max + " characters");
        }
        return trimmed;
    }

    private static BusinessException refused(ErrorCode code, String field, String message) {
        return new BusinessException(code, message, List.of(new FieldError(field, message, code.name())));
    }

    /** The current route version, the newest; empty before the first lock. */
    public Optional<PricingRoute> currentRoute() {
        return routes.isEmpty() ? Optional.empty() : Optional.of(routes.getLast());
    }

    /** The line of id {@code lineId}. */
    public Optional<PricingRequestLine> line(UUID lineId) {
        return lines.stream().filter(l -> l.id().equals(lineId)).findFirst();
    }

    public UUID id() { return id; }
    public String requestNumber() { return requestNumber; }
    public int revisionNo() { return revisionNo; }
    public UUID rootId() { return rootId; }
    public UUID revisionOfId() { return revisionOfId; }
    public UUID customerId() { return customerId; }
    public UUID projectId() { return projectId; }
    public PricingRequestSource source() { return source; }
    public UUID sourceQuoteRequestId() { return sourceQuoteRequestId; }
    public UUID requotedFromQuoteId() { return requotedFromQuoteId; }
    public UUID requotedFromOrderId() { return requotedFromOrderId; }
    public UUID amendsOrderId() { return amendsOrderId; }
    public PricingRequestStatus status() { return status; }
    public int batchCount() { return batchCount; }
    public LocalDate requestedDeliveryDate() { return requestedDeliveryDate; }
    public List<LocalDate> deliveryDates() { return deliveryDates; }
    public PricingDeliveryAddress address() { return address; }
    public String salesNote() { return salesNote; }
    public String belowMoqNote() { return belowMoqNote; }
    public UUID confirmedBy() { return confirmedBy; }
    public Instant confirmedAt() { return confirmedAt; }
    /** By line number. */
    public List<PricingRequestLine> lines() { return lines; }
    /** Every route version, oldest first. */
    public List<PricingRoute> routes() { return List.copyOf(routes); }
    public String fingerprint() { return fingerprint; }
    public Instant routeDueAt() { return routeDueAt; }
    public Instant routeRemindedAt() { return routeRemindedAt; }
    public Instant routeOverdueNotifiedAt() { return routeOverdueNotifiedAt; }
    public Instant costDueAt() { return costDueAt; }
    public Instant costRemindedAt() { return costRemindedAt; }
    public Instant costOverdueNotifiedAt() { return costOverdueNotifiedAt; }
    public Instant costedAt() { return costedAt; }
    public UUID costedBy() { return costedBy; }
    public UUID costsReusedFromId() { return costsReusedFromId; }
    public Instant quotedAt() { return quotedAt; }
    public Instant returnedAt() { return returnedAt; }
    public UUID returnedBy() { return returnedBy; }
    public Step returnedFrom() { return returnedFrom; }
    public String returnReason() { return returnReason; }
    public Instant cancelledAt() { return cancelledAt; }
    public UUID cancelledBy() { return cancelledBy; }
    public String cancelReason() { return cancelReason; }
    public Instant supersededAt() { return supersededAt; }
    public UUID supersededById() { return supersededById; }
    public String revisionReason() { return revisionReason; }
    public long version() { return version; }
}
