package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * <b>A freight overrun review</b> (VC-12; HOP-DONG-API §1.10, §3.4 F5-F8): the dispatcher asks to book a load's vehicle
 * at a price at or above its trip's budget plus the threshold, saying why; the Sales Manager approves it (a note
 * optional) or rejects it (the reason required, the dispatcher is told it); the dispatcher may withdraw it while it
 * waits. {@code REQUESTED → APPROVED | REJECTED | WITHDRAWN}, every decision final.
 *
 * <p><b>Four eyes.</b> Whoever asked never decides - not even an administrator holding every permission (O-11): the
 * point of the review is that a second person agrees to spend more than the budget. The database says it again
 * ({@code ck_freight_overrun_review_four_eyes}).</p>
 *
 * <p>Only a price that needs it is asked about ({@code FREIGHT_OVERRUN_NOT_NEEDED} otherwise, and
 * {@code ck_freight_overrun_review_needed}): an approval of a price under the threshold would be noise in the queue.
 * The trip budget, its status and the threshold are those of the moment it was asked: an approval covers the trip as it
 * was then ({@link FreightOverrunRule#covers}).</p>
 *
 * <p>Pure Java; the service checks permissions, scope and the load's state, and keeps the rows.</p>
 */
public final class FreightOverrunReview {

    /** The longest note or reason, as the columns. */
    public static final int NOTE_MAX = 500;

    public enum Status { REQUESTED, APPROVED, REJECTED, WITHDRAWN }

    public record Snapshot(UUID id, UUID requestId, UUID loadId, UUID carrierId, Status status,
                           BigDecimal priceExclVat, FreightOverrunRule.PriceSource priceSource, String serviceCode,
                           Instant pickupAt, BigDecimal freightBudget, LoadFreightBudget.Status budgetStatus,
                           BigDecimal thresholdPercent, BigDecimal overrunPercent, String requestNote,
                           UUID requestedBy, Instant requestedAt, UUID decidedBy, Instant decidedAt,
                           String decisionNote, long version) { }

    private final UUID id;
    private final UUID requestId;
    private final UUID loadId;
    private final UUID carrierId;
    private Status status;
    private final BigDecimal priceExclVat;
    private final FreightOverrunRule.PriceSource priceSource;
    private final String serviceCode;
    private final Instant pickupAt;
    private final BigDecimal freightBudget;
    private final LoadFreightBudget.Status budgetStatus;
    private final BigDecimal thresholdPercent;
    private final BigDecimal overrunPercent;
    private final String requestNote;
    private final UUID requestedBy;
    private final Instant requestedAt;
    private UUID decidedBy;
    private Instant decidedAt;
    private String decisionNote;
    private final long version;

    private FreightOverrunReview(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.requestId = Objects.requireNonNull(s.requestId(), "requestId");
        this.loadId = Objects.requireNonNull(s.loadId(), "loadId");
        this.carrierId = Objects.requireNonNull(s.carrierId(), "carrierId");
        this.status = Objects.requireNonNull(s.status(), "status");
        this.priceExclVat = Objects.requireNonNull(s.priceExclVat(), "priceExclVat");
        this.priceSource = Objects.requireNonNull(s.priceSource(), "priceSource");
        this.serviceCode = s.serviceCode();
        this.pickupAt = s.pickupAt();
        this.freightBudget = Objects.requireNonNull(s.freightBudget(), "freightBudget");
        this.budgetStatus = Objects.requireNonNull(s.budgetStatus(), "budgetStatus");
        this.thresholdPercent = Objects.requireNonNull(s.thresholdPercent(), "thresholdPercent");
        this.overrunPercent = s.overrunPercent();
        this.requestNote = s.requestNote();
        this.requestedBy = Objects.requireNonNull(s.requestedBy(), "requestedBy");
        this.requestedAt = Objects.requireNonNull(s.requestedAt(), "requestedAt");
        this.decidedBy = s.decidedBy();
        this.decidedAt = s.decidedAt();
        this.decisionNote = s.decisionNote();
        this.version = s.version();
    }

    public static FreightOverrunReview restore(Snapshot snapshot) {
        return new FreightOverrunReview(snapshot);
    }

    /**
     * A new request.
     *
     * @param loadCode    for the messages only
     * @param serviceCode the API carrier's service code of the planned vehicle; null for a price typed by the dispatcher
     * @param budget      the trip's budget as it stands now
     * @throws BusinessException 409 {@code FREIGHT_OVERRUN_NOT_NEEDED} when the price is under the threshold or the trip
     *         has no budget; 400 {@code VALIDATION_FAILED} for a note blank or too long, a price that is not above 0, or
     *         a service code that does not go with the source
     */
    public static FreightOverrunReview request(UUID id, UUID requestId, UUID loadId, String loadCode, UUID carrierId,
                                               BigDecimal priceExclVat, FreightOverrunRule.PriceSource priceSource,
                                               String serviceCode, Instant pickupAt, LoadFreightBudget budget,
                                               BigDecimal thresholdPercent, String note, UUID by, Instant at) {
        Objects.requireNonNull(priceSource, "priceSource");
        if ((priceSource == FreightOverrunRule.PriceSource.CARRIER_ESTIMATE) == (serviceCode == null)) {
            throw new IllegalArgumentException("a carrier's estimate, and only it, names its service code");
        }
        String why = note(note, "note", true);
        if (priceExclVat == null || priceExclVat.signum() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The price asked for is above 0",
                    List.of(FieldError.localized("agreedPrice", "must be above 0", null,
                            "refusal.freight.priceAboveZero"))).localized("refusal.freight.priceAboveZero");
        }
        if (!FreightOverrunRule.needsApproval(budget.status(), budget.budget(), thresholdPercent, priceExclVat)) {
            throw new BusinessException(ErrorCode.FREIGHT_OVERRUN_NOT_NEEDED, (budget.checked()
                    ? "Trip %s: %s is under the approval threshold; book the vehicle directly"
                    : "Trip %s has no complete budget, so its price is not checked; book the vehicle directly")
                    .formatted(loadCode, priceExclVat.toPlainString()))
                    .localized(budget.checked() ? "refusal.freight.overrunUnderThreshold"
                            : "refusal.freight.overrunNotChecked", loadCode,
                            priceExclVat.stripTrailingZeros().toPlainString());
        }
        return new FreightOverrunReview(new Snapshot(id, requestId, loadId, carrierId, Status.REQUESTED, priceExclVat,
                priceSource, serviceCode, pickupAt, budget.budget(), budget.status(), thresholdPercent,
                FreightOverrunRule.overrunPercent(priceExclVat, budget.budget()), why, by, at, null, null, null, 0));
    }

    /**
     * Approved, with an optional note.
     *
     * @throws BusinessException 409 {@code FREIGHT_OVERRUN_REVIEW_NOT_PENDING}; 403 {@code FREIGHT_OVERRUN_REVIEW_SELF}
     */
    public void approve(UUID by, String note, Instant at) {
        requireDecidable(by);
        decide(Status.APPROVED, by, note(note, "note", false), at);
    }

    /**
     * Rejected, with the reason the dispatcher is told.
     *
     * @throws BusinessException 409 {@code FREIGHT_OVERRUN_REVIEW_NOT_PENDING}; 403 {@code FREIGHT_OVERRUN_REVIEW_SELF};
     *         400 {@code VALIDATION_FAILED} without a reason
     */
    public void reject(UUID by, String reason, Instant at) {
        requireDecidable(by);
        decide(Status.REJECTED, by, note(reason, "reason", true), at);
    }

    /**
     * Withdrawn by a dispatcher - the one who asked or another, it is the load's request - while it waits.
     *
     * @throws BusinessException 409 {@code FREIGHT_OVERRUN_REVIEW_NOT_PENDING}
     */
    public void withdraw(UUID by, Instant at) {
        requirePending();
        decide(Status.WITHDRAWN, by, null, at);
    }

    /** As far as covering a booking goes; empty unless APPROVED. */
    public java.util.Optional<FreightOverrunRule.Approval> approval() {
        return status == Status.APPROVED
                ? java.util.Optional.of(new FreightOverrunRule.Approval(id, carrierId, freightBudget, priceExclVat))
                : java.util.Optional.empty();
    }

    /** APPROVED for a trip still budgeted as when it was asked (the goods did not change): it can cover a booking. */
    public boolean usable(BigDecimal currentBudget) {
        return status == Status.APPROVED && currentBudget != null && freightBudget.compareTo(currentBudget) == 0;
    }

    /** The price from which an approval was needed when it was asked, whole VND. */
    public BigDecimal approvalLimit() {
        return FreightOverrunRule.approvalLimit(freightBudget, thresholdPercent);
    }

    private void requireDecidable(UUID by) {
        requirePending();
        Objects.requireNonNull(by, "who decides");
        if (by.equals(requestedBy)) {
            throw new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_SELF,
                    "Someone other than whoever asked approves or rejects the request");
        }
    }

    private void requirePending() {
        if (status != Status.REQUESTED) {
            throw new BusinessException(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_PENDING,
                    "The request is %s, no longer waiting for a decision".formatted(status))
                    .localized("error.FREIGHT_OVERRUN_REVIEW_NOT_PENDING");
        }
    }

    private void decide(Status outcome, UUID by, String note, Instant at) {
        status = outcome;
        decidedBy = Objects.requireNonNull(by, "who decides");
        decidedAt = Objects.requireNonNull(at, "at");
        decisionNote = note;
    }

    /** A note trimmed; blank counts as none; refused when required and absent, or too long. */
    private static String note(String raw, String field, boolean required) {
        String note = raw == null || raw.isBlank() ? null : raw.strip();
        if (note == null && required) {
            String key = "reason".equals(field) ? "refusal.freight.reasonRequired" : "refusal.freight.noteRequired";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The %s is required".formatted(field),
                    List.of(FieldError.localized(field, "must not be blank", null, key))).localized(key);
        }
        if (note != null && note.length() > NOTE_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The %s is at most %d characters"
                    .formatted(field, NOTE_MAX), List.of(FieldError.localized(field, "at most " + NOTE_MAX
                    + " characters", null, "refusal.freight.noteTooLong", NOTE_MAX)))
                    .localized("refusal.freight.noteTooLong", NOTE_MAX);
        }
        return note;
    }

    public Snapshot snapshot() {
        return new Snapshot(id, requestId, loadId, carrierId, status, priceExclVat, priceSource, serviceCode, pickupAt,
                freightBudget, budgetStatus, thresholdPercent, overrunPercent, requestNote, requestedBy, requestedAt,
                decidedBy, decidedAt, decisionNote, version);
    }

    public UUID id() { return id; }
    public UUID requestId() { return requestId; }
    public UUID loadId() { return loadId; }
    public UUID carrierId() { return carrierId; }
    public Status status() { return status; }
    public BigDecimal priceExclVat() { return priceExclVat; }
    public BigDecimal freightBudget() { return freightBudget; }
    public BigDecimal overrunPercent() { return overrunPercent; }
    public UUID requestedBy() { return requestedBy; }
    public UUID decidedBy() { return decidedBy; }
    public String decisionNote() { return decisionNote; }
    public long version() { return version; }
}
