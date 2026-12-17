package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * A pricing request (ADR-0021; KE-HOACH 3.6; BR-Q20, BR-Q21): one customer SKU waiting for a cost sheet that covers
 * some carton counts - a row of the Accountant's queue "waiting for a cost".
 *
 * <p>At most one is OPEN per SKU: a second reason to price the SKU joins it as another {@link Source} and its cartons
 * are priced with the rest; the due time stays the first one's, which is the earliest. It is FULFILLED when a cost
 * sheet in force covers every carton count its live sources ask, and CANCELLED when no live source is left (the quote
 * request closed with no quote, the quote drawn from it cancelled, the SKU retired) or Sales cancel it with a reason.
 * Both ends are final ({@code tg_cost_request_check}).</p>
 *
 * <p>What it must price is always the union of the carton counts of its <b>live</b> sources ({@link #cartons()}): a
 * withdrawn source asks nothing. A quote request has at most one live source on a request; once its source was
 * withdrawn (its design left the request, the quote drawn from it ended) it may ask again with a new source - the
 * withdrawn one stays as the record of what it asked before (SOAT-CODE-3 #1).</p>
 *
 * <p>Pure: no Spring, no JPA. The database states the same rules again ({@code ck_cost_request_*},
 * {@code ck_cost_request_source_*}, {@code uk_cost_request_open}, {@code uk_cost_request_source_request} - live
 * sources only - and {@code tg_cost_request_source_withdrawn_frozen}).</p>
 */
public final class CostRequest {

    /** Longest reason Sales may give when they cancel ({@code cancel_reason varchar(500)}). */
    public static final int MAX_REASON = 500;

    /**
     * The working hours of one working day the pricing policy counts in ({@code cost_request_due_hours}): Vietnam's
     * standard eight-hour day. The calendar ({@link BusinessHours#standard()}, 08:00-17:30) keeps the lunch break
     * inside its opening hours, so eight policy hours are one whole calendar day - "1 ngày làm việc" (LUONG 3.1 step 4,
     * 7.1; SOAT-CODE-3 #10) - and not 16:00 of the day a request opened at 08:00.
     */
    public static final int POLICY_HOURS_PER_DAY = 8;

    public enum Status { OPEN, FULFILLED, CANCELLED }

    /** Why a request was cancelled: by Sales with a reason, its quote request ended with no quote, the SKU retired. */
    public enum CancelKind { BY_SALES, REQUEST_CLOSED, SKU_RETIRED }

    /**
     * Why the SKU needs a cost: a customer's quote request (the system; it may later name the quote drawn from it),
     * Sales asking, a quote drawn up again (the system), or Sales adding a quote request's cartons.
     */
    public enum SourceKind { QUOTE_REQUEST, SALES_ASK, REQUOTE, MERGE_ASK }

    /** The SKU a request is about. */
    public record SkuFacts(UUID customerSkuId, String sku, UUID customerId) {

        public SkuFacts {
            Objects.requireNonNull(customerSkuId, "customerSkuId");
            Objects.requireNonNull(sku, "sku");
            Objects.requireNonNull(customerId, "customerId");
        }
    }

    /** The SKU whose design the request's SKU revises (BR-Q31): "revision of &lt;SKU&gt;" in the queue. */
    public record RevisionOf(UUID customerSkuId, String sku) {

        public RevisionOf {
            Objects.requireNonNull(customerSkuId, "customerSkuId");
            Objects.requireNonNull(sku, "sku");
        }
    }

    /** One reason the request is open, with the carton counts it needs priced. */
    public static final class Source {

        private final UUID id;
        private final SourceKind kind;
        private final UUID quoteRequestId;
        private UUID quoteId;
        private SortedSet<Integer> cartons;
        private final UUID requestedBy;
        private final Instant requestedAt;
        private Instant withdrawnAt;
        private final long version;

        /** Rehydration of a stored source. */
        public Source(UUID id, SourceKind kind, UUID quoteRequestId, UUID quoteId, Collection<Integer> cartons,
                      UUID requestedBy, Instant requestedAt, Instant withdrawnAt, long version) {
            this.id = Objects.requireNonNull(id, "id");
            this.kind = Objects.requireNonNull(kind, "kind");
            this.quoteRequestId = quoteRequestId;
            this.quoteId = quoteId;
            this.cartons = cartonCounts(cartons);
            this.requestedBy = requestedBy;
            this.requestedAt = Objects.requireNonNull(requestedAt, "requestedAt");
            this.withdrawnAt = withdrawnAt;
            this.version = version;
        }

        /**
         * A customer's quote request asks for the SKU (the system opens it); {@code quoteId} the quote Sales drew from
         * the request when it is already drawn, else null.
         */
        public static Source quoteRequest(UUID id, UUID quoteRequestId, UUID quoteId, Collection<Integer> cartons,
                                          Instant at) {
            return new Source(id, SourceKind.QUOTE_REQUEST, Objects.requireNonNull(quoteRequestId, "quoteRequestId"),
                    quoteId, cartons, null, at, null, 0);
        }

        /** Sales press "ask for a cost", from a draft quote ({@code quoteId}) or not. */
        public static Source salesAsk(UUID id, UUID quoteId, Collection<Integer> cartons, UUID requestedBy,
                                      Instant at) {
            return new Source(id, SourceKind.SALES_ASK, null, quoteId, cartons,
                    Objects.requireNonNull(requestedBy, "requestedBy"), at, null, 0);
        }

        /** A quote drawn up again needs the SKU priced (the system, in the requote's transaction; B3.1). */
        public static Source requote(UUID id, UUID quoteId, Collection<Integer> cartons, UUID requestedBy,
                                     Instant at) {
            return new Source(id, SourceKind.REQUOTE, null, Objects.requireNonNull(quoteId, "quoteId"), cartons,
                    requestedBy, at, null, 0);
        }

        /** Whether it still asks for a cost. */
        public boolean live() {
            return withdrawnAt == null;
        }

        /**
         * The quote request asks other cartons of the SKU now, or the quote it names carries fewer: they replace what
         * it asked before. A withdrawn source asks nothing and is never recounted.
         */
        void recount(Collection<Integer> counts) {
            requireLive();
            this.cartons = cartonCounts(counts);
        }

        /** The quote drawn from the source's quote request: named once, never changed ({@code tg_..._immutable}). */
        boolean nameQuote(UUID drawn) {
            if (drawn == null || quoteId != null) {
                return false;
            }
            this.quoteId = drawn;
            return true;
        }

        void withdraw(Instant at) {
            requireLive();
            this.withdrawnAt = at.isBefore(requestedAt) ? requestedAt : at;
        }

        private void requireLive() {
            if (!live()) {
                throw new IllegalStateException("Source " + id + " was withdrawn");
            }
        }

        public UUID id() { return id; }
        public SourceKind kind() { return kind; }
        public UUID quoteRequestId() { return quoteRequestId; }
        public UUID quoteId() { return quoteId; }
        public List<Integer> cartons() { return List.copyOf(cartons); }
        public UUID requestedBy() { return requestedBy; }
        public Instant requestedAt() { return requestedAt; }
        public Instant withdrawnAt() { return withdrawnAt; }
        public long version() { return version; }
    }

    private final UUID id;
    private final SkuFacts sku;
    private Status status;
    private final Instant openedAt;
    private final Instant dueAt;
    private Instant remindedAt;
    private Instant overdueNotifiedAt;
    private UUID fulfilledBySheetId;
    private Instant fulfilledAt;
    private Instant cancelledAt;
    private CancelKind cancelKind;
    private String cancelReason;
    private final RevisionOf revisionOf;
    private final List<Source> sources;
    private final long version;

    /** Rehydration of a stored request: every rule was checked when it was written, the database holds it to them. */
    public CostRequest(UUID id, SkuFacts sku, Status status, Instant openedAt, Instant dueAt, Instant remindedAt,
                       Instant overdueNotifiedAt, UUID fulfilledBySheetId, Instant fulfilledAt, Instant cancelledAt,
                       CancelKind cancelKind, String cancelReason, RevisionOf revisionOf, List<Source> sources,
                       long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.sku = Objects.requireNonNull(sku, "sku");
        this.status = Objects.requireNonNull(status, "status");
        this.openedAt = Objects.requireNonNull(openedAt, "openedAt");
        this.dueAt = Objects.requireNonNull(dueAt, "dueAt");
        this.remindedAt = remindedAt;
        this.overdueNotifiedAt = overdueNotifiedAt;
        this.fulfilledBySheetId = fulfilledBySheetId;
        this.fulfilledAt = fulfilledAt;
        this.cancelledAt = cancelledAt;
        this.cancelKind = cancelKind;
        this.cancelReason = cancelReason;
        this.revisionOf = revisionOf;
        this.sources = new ArrayList<>(sources);
        this.version = version;
    }

    /**
     * A new OPEN request with its first source, due at {@code dueAt} (opening time plus the policy's working hours).
     *
     * @throws IllegalArgumentException a due time not after the opening, or a revision naming the SKU itself - both
     *                                  are the caller's mistakes, never a user's
     */
    public static CostRequest open(UUID id, SkuFacts sku, RevisionOf revisionOf, Source first, Instant openedAt,
                                   Instant dueAt) {
        Objects.requireNonNull(first, "first");
        if (!dueAt.isAfter(openedAt)) {
            throw new IllegalArgumentException("A pricing request is due after it opens");
        }
        if (revisionOf != null && (revisionOf.customerSkuId().equals(sku.customerSkuId())
                || revisionOf.sku().equals(sku.sku()))) {
            throw new IllegalArgumentException("A SKU is not a revision of itself");
        }
        return new CostRequest(id, sku, Status.OPEN, openedAt, dueAt, null, null, null, null, null, null, null,
                revisionOf, List.of(first), 0);
    }

    /**
     * Another reason to price the SKU joins the open request (BR-Q20). A quote request names one live source per
     * request at most ({@code uk_cost_request_source_request}): its later asks recount that one instead; a quote request
     * whose source was withdrawn asks again with a new one.
     *
     * @throws BusinessException {@code COST_REQUEST_NOT_OPEN} once priced or cancelled
     */
    public void add(Source source) {
        requireOpen();
        if (source.quoteRequestId() != null && liveSourceOfQuoteRequest(source.quoteRequestId()).isPresent()) {
            throw new IllegalStateException("Quote request " + source.quoteRequestId() + " is a live source of "
                    + "request " + id + " already");
        }
        sources.add(source);
    }

    /** The live source of a quote request, if any (a withdrawn one asks nothing). */
    public Optional<Source> liveSourceOfQuoteRequest(UUID quoteRequestId) {
        return sources.stream().filter(s -> s.live() && quoteRequestId.equals(s.quoteRequestId())).findFirst();
    }

    /**
     * The quote request asks {@code cartons} of the SKU now, and its quote is {@code drawnQuoteId} when drawn: its live
     * source takes them. Whether anything changed.
     */
    public boolean followQuoteRequest(UUID quoteRequestId, Collection<Integer> cartons, UUID drawnQuoteId) {
        requireOpen();
        Source source = liveSourceOfQuoteRequest(quoteRequestId).orElseThrow(
                () -> new IllegalStateException("No live source of quote request " + quoteRequestId));
        boolean changed = false;
        if (!source.cartons.equals(cartonCounts(cartons))) {
            source.recount(cartons);
            changed = true;
        }
        return source.nameQuote(drawnQuoteId) || changed;
    }

    /**
     * The quote {@code quoteId} carries {@code carried} cartons of the SKU now - none once it was cancelled, expired or
     * converted, or when the SKU is no longer on it (SOAT-CODE-3 #2): every live source naming it keeps only the counts
     * the quote still carries, and a source left with none is withdrawn. A source never asks for more than it did:
     * counts Sales add to the quote are asked by Sales (BR-Q14). Whether anything changed.
     */
    public boolean followQuote(UUID quoteId, Collection<Integer> carried, Instant at) {
        Objects.requireNonNull(quoteId, "quoteId");
        requireOpen();
        SortedSet<Integer> still = new TreeSet<>(carried == null ? List.of() : carried);
        boolean changed = false;
        for (Source source : sources) {
            if (!source.live() || !quoteId.equals(source.quoteId())) {
                continue;
            }
            SortedSet<Integer> kept = new TreeSet<>(source.cartons);
            kept.retainAll(still);
            if (kept.isEmpty()) {
                source.withdraw(at);
                changed = true;
            } else if (!kept.equals(source.cartons)) {
                source.recount(kept);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * When a request opened at {@code openedAt} is due: {@code policyHours} of the pricing policy's working hours on
     * {@code calendar}, each policy day of {@value #POLICY_HOURS_PER_DAY} hours one whole working day of the calendar.
     */
    public static Instant dueAt(BusinessHours calendar, Instant openedAt, int policyHours) {
        Objects.requireNonNull(calendar, "calendar");
        if (policyHours < 1) {
            throw new IllegalArgumentException("A pricing request is due at least one working hour on");
        }
        Duration workingDay = Duration.between(calendar.opens(), calendar.closes());
        return calendar.plus(openedAt, workingDay.multipliedBy(policyHours).dividedBy(POLICY_HOURS_PER_DAY));
    }

    /** Withdraws every live source {@code which} picks; whether any was. */
    public boolean withdrawWhere(Predicate<Source> which, Instant at) {
        requireOpen();
        boolean any = false;
        for (Source source : sources) {
            if (source.live() && which.test(source)) {
                source.withdraw(at);
                any = true;
            }
        }
        return any;
    }

    /** Whether a live source is left; a request with none is cancelled. */
    public boolean hasLiveSource() {
        return sources.stream().anyMatch(Source::live);
    }

    /** The carton counts the live sources ask, ascending, each once. */
    public SortedSet<Integer> cartons() {
        SortedSet<Integer> all = new TreeSet<>();
        sources.stream().filter(Source::live).forEach(s -> all.addAll(s.cartons));
        return Collections.unmodifiableSortedSet(all);
    }

    /**
     * Of the cartons asked, those the SKU's sheet in force ({@code sheet}; empty: none) does not price on {@code day}:
     * no sheet, past its last day, or below its lowest break (BR-Q21: what is still missing).
     */
    public List<Integer> missingCartons(Optional<CostSheet> sheet, LocalDate day) {
        return missing(cartons(), sheet, day);
    }

    /** Of {@code cartons}, those {@code sheet} does not price on {@code day}, ascending. */
    public static List<Integer> missing(Collection<Integer> cartons, Optional<CostSheet> sheet, LocalDate day) {
        return cartonCounts(cartons).stream().filter(c -> !CostSheet.read(sheet, c, day).found()).toList();
    }

    /** Whether {@code sheet} prices every carton count the live sources ask on {@code day}. */
    public boolean coveredBy(Optional<CostSheet> sheet, LocalDate day) {
        return hasLiveSource() && missingCartons(sheet, day).isEmpty();
    }

    /**
     * A cost sheet covering every carton count asked answers the request (BR-Q21): FULFILLED by it.
     *
     * @throws BusinessException {@code COST_REQUEST_NOT_OPEN} once priced or cancelled
     * @throws IllegalArgumentException a sheet of another SKU, or one that leaves a count unpriced
     */
    public void fulfil(CostSheet sheet, LocalDate day, Instant at) {
        requireOpen();
        if (!sheet.customerSkuId().equals(sku.customerSkuId())) {
            throw new IllegalArgumentException("Cost sheet " + sheet.id() + " is not of SKU " + sku.sku());
        }
        if (!coveredBy(Optional.of(sheet), day)) {
            throw new IllegalArgumentException("Cost sheet " + sheet.id() + " does not price cartons "
                    + missingCartons(Optional.of(sheet), day));
        }
        this.status = Status.FULFILLED;
        this.fulfilledBySheetId = sheet.id();
        this.fulfilledAt = at;
    }

    /**
     * Cancelled: every live source is withdrawn with it. Sales say why ({@link CancelKind#BY_SALES}); the system's
     * cancellations carry no reason.
     *
     * @throws BusinessException {@code COST_REQUEST_NOT_OPEN} once priced or cancelled; {@code VALIDATION_FAILED} for
     *         Sales without a reason, or one over {@value #MAX_REASON} characters
     */
    public void cancel(CancelKind kind, String reason, Instant at) {
        requireOpen();
        Objects.requireNonNull(kind, "kind");
        String why = reason == null ? null : reason.strip();
        if (kind == CancelKind.BY_SALES && (why == null || why.isEmpty() || why.length() > MAX_REASON)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say why the pricing request is cancelled, in 1 to "
                    + MAX_REASON + " characters");
        }
        withdrawWhere(s -> true, at);
        this.status = Status.CANCELLED;
        this.cancelKind = kind;
        this.cancelReason = kind == CancelKind.BY_SALES ? why : null;
        this.cancelledAt = at;
    }

    /** Whether it is open and its due time has come. */
    public boolean overdue(Instant now) {
        return status == Status.OPEN && !now.isBefore(dueAt);
    }

    /** Whether the reminder before the due time is to be sent now: open, not overdue, within {@code lead}, unsent. */
    public boolean remindNow(Instant now, Duration lead) {
        return status == Status.OPEN && remindedAt == null && !overdue(now) && !now.isBefore(dueAt.minus(lead));
    }

    /** Whether the overdue notice is to be sent now: overdue and not told yet. */
    public boolean overdueNoticeNow(Instant now) {
        return overdue(now) && overdueNotifiedAt == null;
    }

    /** The reminder before the due time was sent - once ({@code reminded_at} is written once). */
    public void markReminded(Instant at) {
        if (remindedAt != null) {
            throw new IllegalStateException("Request " + id + " was reminded already");
        }
        this.remindedAt = at;
    }

    /** The overdue notice was sent - once. */
    public void markOverdueNotified(Instant at) {
        if (overdueNotifiedAt != null) {
            throw new IllegalStateException("Request " + id + " was told overdue already");
        }
        this.overdueNotifiedAt = at;
    }

    private void requireOpen() {
        if (status != Status.OPEN) {
            throw new BusinessException(ErrorCode.COST_REQUEST_NOT_OPEN, "Pricing request " + id + " is " + status,
                    List.of(), Map.<String, Object>of("status", status.name()));
        }
    }

    /** Carton counts as a request stores them: at least one, each 1 or more, ascending, each once. */
    static SortedSet<Integer> cartonCounts(Collection<Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            throw new IllegalArgumentException("A pricing request names at least one carton count");
        }
        SortedSet<Integer> sorted = new TreeSet<>();
        for (Integer count : counts) {
            if (count == null || count < 1) {
                throw new IllegalArgumentException("A carton count is 1 or more");
            }
            sorted.add(count);
        }
        return sorted;
    }

    public UUID id() { return id; }
    public SkuFacts sku() { return sku; }
    public Status status() { return status; }
    public Instant openedAt() { return openedAt; }
    public Instant dueAt() { return dueAt; }
    public Instant remindedAt() { return remindedAt; }
    public Instant overdueNotifiedAt() { return overdueNotifiedAt; }
    public UUID fulfilledBySheetId() { return fulfilledBySheetId; }
    public Instant fulfilledAt() { return fulfilledAt; }
    public Instant cancelledAt() { return cancelledAt; }
    public CancelKind cancelKind() { return cancelKind; }
    public String cancelReason() { return cancelReason; }
    public RevisionOf revisionOf() { return revisionOf; }
    public List<Source> sources() { return List.copyOf(sources); }
    public long version() { return version; }
}
