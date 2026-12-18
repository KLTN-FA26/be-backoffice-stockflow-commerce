package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The Production Coordinator's request to change a costed pricing request's route (quote rework 18/12; THIET-KE-BE
 * §1.3, §1.4; owner decision step 8): another warehouse, other producers of some lines, or both, with a reason.
 *
 * <pre>
 *   ask ──► REQUESTED ──cost (no line rose)──► APPLIED
 *              │       └─cost (a line rose)──► AWAITING_APPROVAL ──approve──► APPLIED
 *              │                                       │        └─reject───► REJECTED
 *              └──withdraw──► WITHDRAWN ◄──withdraw────┘
 * </pre>
 *
 * <p>The lines it touches are the lines whose producer changes - every line when the warehouse changes, since the
 * freight of each is priced from the warehouse. The Accountant costs each of them (the current cost read under the
 * request's lock, the proposed one typed); when no proposed cost is above its current one the change applies at once,
 * otherwise the Sales Manager decides it - never whoever asked for it or costed it (four eyes). At approval the current
 * costs are read again: one that moved since the costing makes the change stale ({@link #requireCurrentUnchanged}).</p>
 *
 * <p>Pure. Stated again by {@code ck_route_change_request_*}, {@code tg_route_change_request_transition},
 * {@code tg_route_change_request_something_changes}, {@code uk_route_change_request_open} (V20270421000400).</p>
 */
public final class RouteChangeRequest {

    /** Longest reason the coordinator gives ({@code varchar(1000)}). */
    public static final int MAX_REASON = 1000;
    /** Longest note of a costing, a decision or a withdrawal ({@code varchar(500)}). */
    public static final int MAX_NOTE = 500;

    /** A line the change touches: the producer asked for (null: unchanged), and its two costs from the costing on. */
    public static final class Line {

        private final UUID pricingRequestLineId;
        private final UUID producerId;
        private BigDecimal currentUnitCost;
        private BigDecimal proposedUnitCost;

        public Line(UUID pricingRequestLineId, UUID producerId, BigDecimal currentUnitCost,
                    BigDecimal proposedUnitCost) {
            this.pricingRequestLineId = Objects.requireNonNull(pricingRequestLineId, "pricingRequestLineId");
            this.producerId = producerId;
            this.currentUnitCost = currentUnitCost;
            this.proposedUnitCost = proposedUnitCost;
        }

        /** Whether its proposed cost is above its current one. */
        public boolean rose() {
            return currentUnitCost != null && proposedUnitCost != null
                    && proposedUnitCost.compareTo(currentUnitCost) > 0;
        }

        public UUID pricingRequestLineId() { return pricingRequestLineId; }
        public UUID producerId() { return producerId; }
        public BigDecimal currentUnitCost() { return currentUnitCost; }
        public BigDecimal proposedUnitCost() { return proposedUnitCost; }
    }

    private final UUID id;
    private final UUID pricingRequestId;
    private RouteChangeStatus status;
    private final UUID fromRouteId;
    private final UUID warehouseId;
    private final String reason;
    private final UUID requestedBy;
    private final Instant requestedAt;
    private UUID costedBy;
    private Instant costedAt;
    private LocalDate costValidUntil;
    private String costNote;
    private Boolean costRose;
    private UUID decidedBy;
    private Instant decidedAt;
    private String decisionNote;
    private UUID appliedRouteId;
    private UUID withdrawnBy;
    private Instant withdrawnAt;
    private String withdrawReason;
    private final List<Line> lines;
    private final long version;

    /** Rehydration of a stored change. */
    public RouteChangeRequest(UUID id, UUID pricingRequestId, RouteChangeStatus status, UUID fromRouteId,
                              UUID warehouseId, String reason, UUID requestedBy, Instant requestedAt, UUID costedBy,
                              Instant costedAt, LocalDate costValidUntil, String costNote, Boolean costRose,
                              UUID decidedBy, Instant decidedAt, String decisionNote, UUID appliedRouteId,
                              UUID withdrawnBy, Instant withdrawnAt, String withdrawReason, List<Line> lines,
                              long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.pricingRequestId = Objects.requireNonNull(pricingRequestId, "pricingRequestId");
        this.status = Objects.requireNonNull(status, "status");
        this.fromRouteId = Objects.requireNonNull(fromRouteId, "fromRouteId");
        this.warehouseId = warehouseId;
        this.reason = Objects.requireNonNull(reason, "reason");
        this.requestedBy = Objects.requireNonNull(requestedBy, "requestedBy");
        this.requestedAt = Objects.requireNonNull(requestedAt, "requestedAt");
        this.costedBy = costedBy;
        this.costedAt = costedAt;
        this.costValidUntil = costValidUntil;
        this.costNote = costNote;
        this.costRose = costRose;
        this.decidedBy = decidedBy;
        this.decidedAt = decidedAt;
        this.decisionNote = decisionNote;
        this.appliedRouteId = appliedRouteId;
        this.withdrawnBy = withdrawnBy;
        this.withdrawnAt = withdrawnAt;
        this.withdrawReason = withdrawReason;
        this.lines = lines.stream().sorted(Comparator.comparing(Line::pricingRequestLineId)).toList();
        this.version = version;
    }

    /**
     * The coordinator asks to change {@code request}'s current route: to {@code warehouseId} (null: the warehouse stays)
     * and/or the producers of {@code producerByLine} (line id to producer; lines left out keep theirs).
     *
     * @param openExists whether the request has a change REQUESTED or AWAITING_APPROVAL already
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_ALLOWED} ({@code details.reason} NOT_COSTED for a request not
     *         COSTED or QUOTED - on AWAITING_COST the route is corrected instead; ALREADY_OPEN; NOTHING_CHANGES);
     *         {@code VALIDATION_FAILED} for a reason missing or over {@value #MAX_REASON} characters
     */
    public static RouteChangeRequest ask(UUID id, PricingRequest request, UUID warehouseId,
                                         Map<UUID, UUID> producerByLine, boolean openExists, String reason, UUID by,
                                         Instant at) {
        Objects.requireNonNull(by, "by");
        if (request.status() != PricingRequestStatus.COSTED && request.status() != PricingRequestStatus.QUOTED) {
            throw notAllowed("NOT_COSTED", "Pricing request " + request.requestNumber() + " is " + request.status());
        }
        if (openExists) {
            throw notAllowed("ALREADY_OPEN", "Pricing request " + request.requestNumber()
                    + " has a route change waiting already");
        }
        String why = text(reason, MAX_REASON, "reason", true);
        PricingRoute current = request.currentRoute().orElseThrow();
        boolean warehouseChanges = warehouseId != null && !warehouseId.equals(current.warehouseId());
        List<Line> lines = new ArrayList<>();
        for (PricingRequestLine line : request.lines()) {
            UUID asked = producerByLine.get(line.id());
            boolean producerChanges = asked != null && !asked.equals(current.producerOf(line.id()).orElse(null));
            if (producerChanges || warehouseChanges) {
                lines.add(new Line(line.id(), producerChanges ? asked : null, null, null));
            }
        }
        if (!producerByLine.keySet().stream().allMatch(lineId -> request.line(lineId).isPresent())) {
            throw new IllegalArgumentException("a producer named for a line not of request " + request.requestNumber());
        }
        if (lines.isEmpty()) {
            throw notAllowed("NOTHING_CHANGES", "The change asks for the route pricing request "
                    + request.requestNumber() + " has");
        }
        return new RouteChangeRequest(id, request.id(), RouteChangeStatus.REQUESTED, current.id(),
                warehouseChanges ? warehouseId : null, why, by, at, null, null, null, null, null, null, null, null,
                null, null, null, null, lines, 0);
    }

    /**
     * The Accountant costs the change: each touched line's current cost (its sheet in force, read under the request's
     * lock) and the proposed one, valid until {@code validUntil}. Answers whether a cost rose: then AWAITING_APPROVAL;
     * otherwise it stays REQUESTED, costed, for the caller to {@link #applyWithoutApproval apply} before it is saved: a
     * change is never stored REQUESTED and costed ({@code ck_route_change_request_costed}).
     *
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_ALLOWED} unless REQUESTED and not costed;
     *         {@code PRICING_COSTS_INCOMPLETE} for a line without a cost (field errors {@code lines[i].proposedUnitCost});
     *         {@code VALIDATION_FAILED} for a cost not above 0 or not whole, or a note over {@value #MAX_NOTE}
     */
    public boolean cost(Map<UUID, BigDecimal> currentByLine, Map<UUID, BigDecimal> proposedByLine,
                        LocalDate validUntil, String note, UUID by, Instant at) {
        Objects.requireNonNull(by, "by");
        Objects.requireNonNull(validUntil, "validUntil");
        if (status != RouteChangeStatus.REQUESTED || costedAt != null) {
            throw notAllowed("STATE", "Route change " + id + " is " + status + (costedAt != null ? ", costed" : ""));
        }
        List<FieldError> missing = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            BigDecimal proposed = proposedByLine.get(line.pricingRequestLineId);
            BigDecimal current = currentByLine.get(line.pricingRequestLineId);
            if (proposed == null || current == null) {
                missing.add(FieldError.of("lines[" + i + "].proposedUnitCost", "A line the change touches has no cost"));
            } else if (!wholePositive(proposed) || !wholePositive(current)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A unit cost is whole VND, above 0",
                        List.of(FieldError.of("lines[" + i + "].proposedUnitCost", "A unit cost is whole VND, above 0")));
            }
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.PRICING_COSTS_INCOMPLETE, missing.getFirst().message(), missing);
        }
        String why = text(note, MAX_NOTE, "costNote", false);
        for (Line line : lines) {
            line.currentUnitCost = currentByLine.get(line.pricingRequestLineId);
            line.proposedUnitCost = proposedByLine.get(line.pricingRequestLineId);
        }
        this.costedBy = by;
        this.costedAt = at;
        this.costValidUntil = validUntil;
        this.costNote = why;
        this.costRose = lines.stream().anyMatch(Line::rose);
        if (costRose) {
            this.status = RouteChangeStatus.AWAITING_APPROVAL;
        }
        return costRose;
    }

    /**
     * A change costed with no cost risen applies at once: APPLIED, naming the route version it wrote.
     *
     * @throws IllegalStateException a change not costed, or one whose cost rose (the Sales Manager decides those)
     */
    public void applyWithoutApproval(UUID appliedRoute) {
        if (status != RouteChangeStatus.REQUESTED || costedAt == null || Boolean.TRUE.equals(costRose)) {
            throw new IllegalStateException("Route change " + id + " is not applied without approval");
        }
        this.status = RouteChangeStatus.APPLIED;
        this.appliedRouteId = Objects.requireNonNull(appliedRoute, "appliedRoute");
    }

    /**
     * The Sales Manager approves a change whose cost rose: APPLIED, naming the route version it wrote.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_SAME_PERSON} for whoever asked for or costed it (checked first);
     *         {@code ROUTE_CHANGE_NOT_ALLOWED} unless AWAITING_APPROVAL; {@code VALIDATION_FAILED} for a long note
     */
    public void approve(UUID by, String note, UUID appliedRoute, Instant at) {
        requireOtherPerson(by);
        requireAwaitingApproval();
        this.decisionNote = text(note, MAX_NOTE, "decisionNote", false);
        this.decidedBy = by;
        this.decidedAt = at;
        this.status = RouteChangeStatus.APPLIED;
        this.appliedRouteId = Objects.requireNonNull(appliedRoute, "appliedRoute");
    }

    /**
     * The Sales Manager rejects a change whose cost rose, with a reason: the route and the costs stay.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_SAME_PERSON}; {@code ROUTE_CHANGE_NOT_ALLOWED} unless
     *         AWAITING_APPROVAL; {@code VALIDATION_FAILED} for a reason missing or over {@value #MAX_NOTE} characters
     */
    public void reject(UUID by, String note, Instant at) {
        requireOtherPerson(by);
        requireAwaitingApproval();
        this.decisionNote = text(note, MAX_NOTE, "decisionNote", true);
        this.decidedBy = by;
        this.decidedAt = at;
        this.status = RouteChangeStatus.REJECTED;
    }

    /**
     * The coordinator withdraws the change while it waits, with a reason.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_NOT_ALLOWED} once applied, rejected or withdrawn;
     *         {@code VALIDATION_FAILED} for a reason missing or over {@value #MAX_NOTE} characters
     */
    public void withdraw(UUID by, String why, Instant at) {
        Objects.requireNonNull(by, "by");
        if (!status.open()) {
            throw notAllowed("STATE", "Route change " + id + " is " + status);
        }
        this.withdrawReason = text(why, MAX_NOTE, "withdrawReason", true);
        this.withdrawnBy = by;
        this.withdrawnAt = at;
        this.status = RouteChangeStatus.WITHDRAWN;
    }

    /**
     * The current costs read again at approval are those the costing saw.
     *
     * @throws BusinessException {@code ROUTE_CHANGE_STALE} when one moved: the Accountant costs the change again
     */
    public void requireCurrentUnchanged(Map<UUID, BigDecimal> currentByLine) {
        for (Line line : lines) {
            BigDecimal now = currentByLine.get(line.pricingRequestLineId);
            if (line.currentUnitCost == null || now == null || now.compareTo(line.currentUnitCost) != 0) {
                throw new BusinessException(ErrorCode.ROUTE_CHANGE_STALE, "The cost of line "
                        + line.pricingRequestLineId + " moved since route change " + id + " was costed", List.of(),
                        Map.<String, Object>of("lineId", line.pricingRequestLineId.toString()));
            }
        }
    }

    private void requireOtherPerson(UUID by) {
        Objects.requireNonNull(by, "by");
        if (by.equals(requestedBy) || by.equals(costedBy)) {
            throw new BusinessException(ErrorCode.ROUTE_CHANGE_SAME_PERSON, "Whoever asked for or costed route change "
                    + id + " does not decide it");
        }
    }

    private void requireAwaitingApproval() {
        if (status != RouteChangeStatus.AWAITING_APPROVAL) {
            throw notAllowed("STATE", "Route change " + id + " is " + status);
        }
    }

    static BusinessException notAllowed(String reason, String message) {
        return new BusinessException(ErrorCode.ROUTE_CHANGE_NOT_ALLOWED, message, List.of(),
                Map.<String, Object>of("reason", reason));
    }

    private static boolean wholePositive(BigDecimal value) {
        return value.signum() > 0 && value.stripTrailingZeros().scale() <= 0;
    }

    private static String text(String value, int max, String field, boolean required) {
        String trimmed = value == null || value.isBlank() ? null : value.strip();
        if ((required && trimmed == null) || (trimmed != null && trimmed.length() > max)) {
            String message = required ? "Say why, in 1 to " + max + " characters" : field + " is at most " + max
                    + " characters";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new FieldError(field, message, ErrorCode.VALIDATION_FAILED.name())));
        }
        return trimmed;
    }

    public UUID id() { return id; }
    public UUID pricingRequestId() { return pricingRequestId; }
    public RouteChangeStatus status() { return status; }
    public UUID fromRouteId() { return fromRouteId; }
    /** The warehouse asked for; null when the warehouse stays. */
    public UUID warehouseId() { return warehouseId; }
    public String reason() { return reason; }
    public UUID requestedBy() { return requestedBy; }
    public Instant requestedAt() { return requestedAt; }
    public UUID costedBy() { return costedBy; }
    public Instant costedAt() { return costedAt; }
    public LocalDate costValidUntil() { return costValidUntil; }
    public String costNote() { return costNote; }
    public Boolean costRose() { return costRose; }
    public UUID decidedBy() { return decidedBy; }
    public Instant decidedAt() { return decidedAt; }
    public String decisionNote() { return decisionNote; }
    public UUID appliedRouteId() { return appliedRouteId; }
    public UUID withdrawnBy() { return withdrawnBy; }
    public Instant withdrawnAt() { return withdrawnAt; }
    public String withdrawReason() { return withdrawReason; }
    /** By request line id. */
    public List<Line> lines() { return lines; }
    public long version() { return version; }
}
