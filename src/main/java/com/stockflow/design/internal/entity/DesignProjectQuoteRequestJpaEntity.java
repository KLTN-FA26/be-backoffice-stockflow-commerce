package com.stockflow.design.internal.entity;

import com.stockflow.design.internal.domain.DesiredDelivery;
import com.stockflow.design.internal.domain.MergeAsk;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.design.internal.domain.QuoteRequestStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * {@code design.design_project_quote_request}: one quote a customer asks over approved designs of a project, with one
 * delivery date (kltn-docs 12 §4.11, BR-21); its lines are {@link DesignProjectQuoteRequestLineJpaEntity}.
 *
 * <p>One is open per project and delivery address at a time ({@code uk_design_project_quote_request_open_address},
 * flow audit 2026-12-03 §3): while it is open, asking again for that address changes what it asks - the customer's
 * latest wish is what the sales staff answer - and asking the same again changes nothing. The sales staff close it once answered; then nothing changes and the project asks
 * anew. {@code ck_design_project_quote_request_closed} states the closing in the database too.</p>
 *
 * <p>Closed by nobody when the customer emptied it or its designs were all deleted (BR-25.4, BR-25.5); by a salesperson
 * when a quote answered it, or when they closed it with a reason because it hung - a returned design never fixed
 * (BR-25.3, {@code ck_design_project_quote_request_close_reason}).</p>
 */
@Entity
@Table(name = "design_project_quote_request", schema = "design")
public class DesignProjectQuoteRequestJpaEntity extends BaseEntity {

    @Column(name = "project_id", nullable = false, updatable = false)
    private UUID projectId;
    @Column(name = "requested_by", nullable = false, updatable = false)
    private UUID requestedBy;
    @Column(name = "desired_delivery_date")
    private LocalDate desiredDeliveryDate;
    /**
     * Plan 2 of 2026-12-04, section C: every delivery date the customer suggested, ascending, the first being
     * {@link #desiredDeliveryDate}; empty for one date or none ({@code ck_dpqr_desired_dates}).
     */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    @Column(name = "desired_delivery_dates", nullable = false, columnDefinition = "date[]")
    private LocalDate[] desiredDeliveryDates = new LocalDate[0];
    /** How many deliveries the customer would like (V20270421004000); null when not asked. */
    @Column(name = "desired_batch_count")
    private Short desiredBatchCount;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private QuoteRequestStatus status;
    @Column(name = "closed_at")
    private Instant closedAt;
    @Column(name = "closed_by")
    private UUID closedBy;
    @Column(name = "close_reason", length = 1000)
    private String closeReason;
    /**
     * Written once: the database sets it to NULL when the customer deletes the address from the book (ON DELETE SET
     * NULL), and an update writing back the id this copy holds would undo that - and meet the foreign key.
     */
    @Column(name = "delivery_address_id", updatable = false)
    private UUID deliveryAddressId;
    @Column(name = "address_key", nullable = false, updatable = false)
    private UUID addressKey;
    /** Flow audit 2026-12-03 §4: the quote a merge ask names; null on an ordinary request. Never changes. */
    @Column(name = "merge_quote_id", updatable = false)
    private UUID mergeQuoteId;
    @Column(name = "merged_into_quote_id")
    private UUID mergedIntoQuoteId;
    @Enumerated(EnumType.STRING)
    @Column(name = "merge_outcome", length = 12)
    private MergeAsk.Outcome mergeOutcome;
    @Column(name = "merge_decided_at")
    private Instant mergeDecidedAt;
    @Column(name = "merge_decided_by")
    private UUID mergeDecidedBy;
    @Column(name = "merge_decline_reason", length = MergeAsk.MAX_DECLINE_REASON)
    private String mergeDeclineReason;

    protected DesignProjectQuoteRequestJpaEntity() {
    }

    /** The key of a request asked with no delivery address: the customer had none ({@code address_key}). */
    public static final UUID NO_ADDRESS = new UUID(0L, 0L);

    public DesignProjectQuoteRequestJpaEntity(UUID projectId, UUID requestedBy, LocalDate desiredDeliveryDate) {
        this(projectId, requestedBy, desiredDeliveryDate, null);
    }

    /**
     * @param deliveryAddressId a SHIPPING address of the project's customer
     *                          ({@code tg_design_project_quote_request_address}), or null when the customer has none:
     *                          the request is then the project's one without an address
     */
    public DesignProjectQuoteRequestJpaEntity(UUID projectId, UUID requestedBy, LocalDate desiredDeliveryDate,
                                              UUID deliveryAddressId) {
        this(projectId, requestedBy, DesiredDelivery.of(desiredDeliveryDate), deliveryAddressId);
    }

    /** As asked with the delivery dates the customer suggested (plan 2 of 2026-12-04, section C). */
    public DesignProjectQuoteRequestJpaEntity(UUID projectId, UUID requestedBy, DesiredDelivery desired,
                                              UUID deliveryAddressId) {
        super(Identifiers.newId());
        this.projectId = projectId;
        this.requestedBy = requestedBy;
        wish(desired);
        this.status = QuoteRequestStatus.OPEN;
        this.deliveryAddressId = deliveryAddressId;
        this.addressKey = keyOf(deliveryAddressId);
    }

    /**
     * A merge ask (flow audit 2026-12-03 §4.3): the customer asks to merge designs into {@code mergeQuoteId}, a quote of
     * the project ({@code tg_dpqr_merge_target}); waiting for Sales until decided.
     */
    public static DesignProjectQuoteRequestJpaEntity mergeAsk(UUID projectId, UUID requestedBy,
                                                              LocalDate desiredDeliveryDate, UUID deliveryAddressId,
                                                              UUID mergeQuoteId) {
        return mergeAsk(projectId, requestedBy, DesiredDelivery.of(desiredDeliveryDate), deliveryAddressId,
                mergeQuoteId);
    }

    /** {@link #mergeAsk(UUID, UUID, LocalDate, UUID, UUID)} with the delivery dates suggested (plan 2, section C). */
    public static DesignProjectQuoteRequestJpaEntity mergeAsk(UUID projectId, UUID requestedBy,
                                                              DesiredDelivery desired, UUID deliveryAddressId,
                                                              UUID mergeQuoteId) {
        DesignProjectQuoteRequestJpaEntity ask = new DesignProjectQuoteRequestJpaEntity(projectId, requestedBy,
                desired, deliveryAddressId);
        ask.mergeQuoteId = java.util.Objects.requireNonNull(mergeQuoteId, "mergeQuoteId");
        return ask;
    }

    /** Where the merge ask stands; {@link MergeAsk.State#NONE} for an ordinary request. */
    public MergeAsk.State mergeState() {
        return MergeAsk.stateOf(status == QuoteRequestStatus.OPEN, mergeQuoteId, mergeOutcome);
    }

    /**
     * Sales merged the lines into {@code intoQuoteId} (§4.4 step 8): the ask is answered, so it closes.
     *
     * @throws IllegalStateException unless it is waiting
     */
    public void absorbInto(UUID intoQuoteId, Instant at, UUID by) {
        MergeAsk.requirePending(mergeState(), getId());
        mergeOutcome = MergeAsk.Outcome.ABSORBED;
        mergedIntoQuoteId = java.util.Objects.requireNonNull(intoQuoteId, "intoQuoteId");
        mergeDecidedAt = at;
        mergeDecidedBy = by;
        close(at, by);
    }

    /**
     * Declined by Sales ({@code by}), or by the system (null) when the quote was cancelled or expired (§4.4, §4.6):
     * the ask becomes an ordinary request of its project and address, or closes when {@code reopen} is false - the
     * address already has an ordinary request open (Q12).
     *
     * @throws IllegalStateException unless it is waiting
     */
    public void declineMerge(String reason, boolean reopen, Instant at, UUID by) {
        MergeAsk.requirePending(mergeState(), getId());
        mergeOutcome = MergeAsk.Outcome.DECLINED;
        mergeDeclineReason = MergeAsk.requireReason(reason);
        mergeDecidedAt = at;
        mergeDecidedBy = by;
        if (!reopen) {
            close(at, by);
        }
    }

    /**
     * The customer took the ask back (§4.5): closed, or an ordinary request of its address ({@code reopen}).
     *
     * @throws IllegalStateException unless it is waiting
     */
    public void withdrawMerge(boolean reopen, Instant at, UUID by) {
        MergeAsk.requirePending(mergeState(), getId());
        mergeOutcome = MergeAsk.Outcome.WITHDRAWN;
        mergeDecidedAt = at;
        mergeDecidedBy = by;
        if (!reopen) {
            close(at, null);
        }
    }

    /** The unique key of a request asked for {@code deliveryAddressId}: the address, or {@link #NO_ADDRESS}. */
    public static UUID keyOf(UUID deliveryAddressId) {
        return deliveryAddressId == null ? NO_ADDRESS : deliveryAddressId;
    }

    /**
     * Asked again, differently, while open: the date is the latest one asked (the lines are replaced beside it).
     *
     * @throws IllegalStateException once closed - the caller opens a new request instead
     */
    public void askAgain(LocalDate nextDesiredDeliveryDate) {
        askAgain(DesiredDelivery.of(nextDesiredDeliveryDate));
    }

    /** {@link #askAgain(LocalDate)} with the delivery dates suggested now (plan 2 of 2026-12-04, section C). */
    public void askAgain(DesiredDelivery next) {
        if (status != QuoteRequestStatus.OPEN) {
            throw new IllegalStateException("Project quote request " + getId() + " is closed");
        }
        wish(next);
    }

    private void wish(DesiredDelivery desired) {
        DesiredDelivery given = desired == null ? DesiredDelivery.NONE : desired;
        desiredDeliveryDate = given.date();
        desiredDeliveryDates = given.dates().toArray(LocalDate[]::new);
        desiredBatchCount = given.batchCount() == null ? null : given.batchCount().shortValue();
    }

    /** When the customer would like the goods: the first date, and every date when they suggested several. */
    public DesiredDelivery desiredDelivery() {
        return new DesiredDelivery(desiredDeliveryDate, getDesiredDeliveryDates(), getDesiredBatchCount());
    }

    /**
     * Closed by {@code by}, the salesperson whose quote answered it, or by nobody (null): emptied by the customer, or
     * every design of it deleted. Closing a closed request changes nothing.
     */
    public void close(Instant at, UUID by) {
        if (status == QuoteRequestStatus.OPEN) {
            status = QuoteRequestStatus.CLOSED;
            closedAt = at;
            closedBy = by;
        }
    }

    /** Closed without a quote by the salesperson {@code by}, who says why (BR-25.3). Closing a closed one changes nothing. */
    public void closeByStaff(Instant at, UUID by, String reason) {
        if (status == QuoteRequestStatus.OPEN) {
            close(at, by);
            closeReason = reason;
        }
    }

    /**
     * Open again (decision of 19/12/2026): the pricing request Sales confirmed from it was cancelled, so nothing answers
     * it any more and Sales confirm it anew. What closed it is forgotten; an open request changes nothing.
     */
    public void reopen() {
        if (status == QuoteRequestStatus.CLOSED) {
            status = QuoteRequestStatus.OPEN;
            closedAt = null;
            closedBy = null;
            closeReason = null;
        }
    }

    public UUID getProjectId() { return projectId; }
    public UUID getRequestedBy() { return requestedBy; }
    public LocalDate getDesiredDeliveryDate() { return desiredDeliveryDate; }
    public Integer getDesiredBatchCount() { return desiredBatchCount == null ? null : desiredBatchCount.intValue(); }
    public java.util.List<LocalDate> getDesiredDeliveryDates() {
        return desiredDeliveryDates == null ? java.util.List.of() : java.util.List.of(desiredDeliveryDates);
    }
    public QuoteRequestStatus getStatus() { return status; }
    public Instant getClosedAt() { return closedAt; }
    public UUID getClosedBy() { return closedBy; }
    public String getCloseReason() { return closeReason; }
    /** The address asked for; null when there was none, or once the customer deleted it from the book. */
    public UUID getDeliveryAddressId() { return deliveryAddressId; }
    public UUID getAddressKey() { return addressKey; }
    public UUID getMergeQuoteId() { return mergeQuoteId; }
    public UUID getMergedIntoQuoteId() { return mergedIntoQuoteId; }
    public MergeAsk.Outcome getMergeOutcome() { return mergeOutcome; }
    public Instant getMergeDecidedAt() { return mergeDecidedAt; }
    public UUID getMergeDecidedBy() { return mergeDecidedBy; }
    public String getMergeDeclineReason() { return mergeDeclineReason; }
}
