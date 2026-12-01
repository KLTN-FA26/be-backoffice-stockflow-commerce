package com.stockflow.fulfillment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.fulfillment.internal.domain.FreightOverrunReview;
import com.stockflow.fulfillment.internal.domain.FreightOverrunRule;
import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of a freight overrun review (table {@code fulfillment.freight_overrun_review}, V20270203000410; VC-12).
 * Not the domain model: {@link FreightOverrunReview} holds the rules; the service copies between the two. What was asked
 * never changes after the insert; only the decision is written later.
 */
@Entity
@Table(name = "freight_overrun_review", schema = "fulfillment")
public class FreightOverrunReviewJpaEntity extends BaseEntity {

    @Column(name = "request_id", nullable = false, updatable = false) private UUID requestId;
    @Column(name = "load_id", nullable = false, updatable = false) private UUID loadId;
    @Column(name = "carrier_id", nullable = false, updatable = false) private UUID carrierId;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16) private FreightOverrunReview.Status status;
    @Column(name = "price_excl_vat", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal priceExclVat;
    @Enumerated(EnumType.STRING)
    @Column(name = "price_source", nullable = false, updatable = false, length = 24)
    private FreightOverrunRule.PriceSource priceSource;
    @Column(name = "service_code", updatable = false, length = 64) private String serviceCode;
    @Column(name = "pickup_at", updatable = false) private Instant pickupAt;
    @Column(name = "freight_budget", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal freightBudget;
    @Enumerated(EnumType.STRING)
    @Column(name = "budget_status", nullable = false, updatable = false, length = 8)
    private LoadFreightBudget.Status budgetStatus;
    @Column(name = "threshold_percent", nullable = false, updatable = false, precision = 5, scale = 2)
    private BigDecimal thresholdPercent;
    @Column(name = "overrun_percent", updatable = false, precision = 9, scale = 2) private BigDecimal overrunPercent;
    @Column(name = "request_note", nullable = false, updatable = false, length = 500) private String requestNote;
    @Column(name = "requested_by", nullable = false, updatable = false) private UUID requestedBy;
    @Column(name = "requested_at", nullable = false, updatable = false) private Instant requestedAt;
    @Column(name = "decided_by") private UUID decidedBy;
    @Column(name = "decided_at") private Instant decidedAt;
    @Column(name = "decision_note", length = 500) private String decisionNote;

    protected FreightOverrunReviewJpaEntity() {
    }

    /** A new row for a review just asked. */
    public FreightOverrunReviewJpaEntity(FreightOverrunReview.Snapshot s) {
        super(s.id());
        this.requestId = s.requestId();
        this.loadId = s.loadId();
        this.carrierId = s.carrierId();
        this.priceExclVat = s.priceExclVat();
        this.priceSource = s.priceSource();
        this.serviceCode = s.serviceCode();
        this.pickupAt = s.pickupAt();
        this.freightBudget = s.freightBudget();
        this.budgetStatus = s.budgetStatus();
        this.thresholdPercent = s.thresholdPercent();
        this.overrunPercent = s.overrunPercent();
        this.requestNote = s.requestNote();
        this.requestedBy = s.requestedBy();
        this.requestedAt = s.requestedAt();
        apply(s);
    }

    /** The decision: what may change after the review was asked. */
    public void apply(FreightOverrunReview.Snapshot s) {
        this.status = s.status();
        this.decidedBy = s.decidedBy();
        this.decidedAt = s.decidedAt();
        this.decisionNote = s.decisionNote();
    }

    public FreightOverrunReview toDomain() {
        return FreightOverrunReview.restore(new FreightOverrunReview.Snapshot(getId(), requestId, loadId, carrierId,
                status, priceExclVat, priceSource, serviceCode, pickupAt, freightBudget, budgetStatus,
                thresholdPercent, overrunPercent, requestNote, requestedBy, requestedAt, decidedBy, decidedAt,
                decisionNote, getVersion()));
    }

    public UUID getRequestId() { return requestId; }
    public UUID getLoadId() { return loadId; }
    public UUID getCarrierId() { return carrierId; }
    public FreightOverrunReview.Status getStatus() { return status; }
    public BigDecimal getPriceExclVat() { return priceExclVat; }
    public FreightOverrunRule.PriceSource getPriceSource() { return priceSource; }
    public String getServiceCode() { return serviceCode; }
    public Instant getPickupAt() { return pickupAt; }
    public BigDecimal getFreightBudget() { return freightBudget; }
    public LoadFreightBudget.Status getBudgetStatus() { return budgetStatus; }
    public BigDecimal getThresholdPercent() { return thresholdPercent; }
    public BigDecimal getOverrunPercent() { return overrunPercent; }
    public String getRequestNote() { return requestNote; }
    public UUID getRequestedBy() { return requestedBy; }
    public Instant getRequestedAt() { return requestedAt; }
    public UUID getDecidedBy() { return decidedBy; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getDecisionNote() { return decisionNote; }
}
