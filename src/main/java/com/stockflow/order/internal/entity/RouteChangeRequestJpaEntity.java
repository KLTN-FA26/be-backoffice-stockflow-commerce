package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.route_change_request} (V20270421000400): the coordinator's request to change a costed pricing
 * request's route. What it asks never changes and its moments are written once ({@code tg_route_change_request_immutable}).
 * Its lines are entities of their own ({@link RouteChangeRequestLineJpaEntity}), persisted with it by cascade and changed
 * in place at the costing - never deleted and inserted again, which an element collection would do and the line trigger
 * refuses.
 *
 * <p>A new change is inserted REQUESTED and uncosted ({@code tg_route_change_request_transition}).</p>
 */
@Entity
@Table(name = "route_change_request", schema = "ordering")
public class RouteChangeRequestJpaEntity extends BaseEntity {

    @Column(name = "pricing_request_id", nullable = false, updatable = false) private UUID pricingRequestId;
    @Column(name = "status", nullable = false, length = 20) private String status;
    @Column(name = "from_route_id", nullable = false, updatable = false) private UUID fromRouteId;
    @Column(name = "warehouse_id", updatable = false) private UUID warehouseId;
    @Column(name = "reason", nullable = false, updatable = false, length = 1000) private String reason;
    @Column(name = "requested_by", nullable = false, updatable = false) private UUID requestedBy;
    @Column(name = "requested_at", nullable = false, updatable = false) private Instant requestedAt;
    @Column(name = "costed_by") private UUID costedBy;
    @Column(name = "costed_at") private Instant costedAt;
    @Column(name = "cost_valid_until") private LocalDate costValidUntil;
    @Column(name = "cost_note", length = 500) private String costNote;
    @Column(name = "cost_rose") private Boolean costRose;
    @Column(name = "decided_by") private UUID decidedBy;
    @Column(name = "decided_at") private Instant decidedAt;
    @Column(name = "decision_note", length = 500) private String decisionNote;
    @Column(name = "applied_route_id") private UUID appliedRouteId;
    @Column(name = "withdrawn_by") private UUID withdrawnBy;
    @Column(name = "withdrawn_at") private Instant withdrawnAt;
    @Column(name = "withdraw_reason", length = 500) private String withdrawReason;

    @OneToMany(mappedBy = "change", cascade = CascadeType.PERSIST, fetch = FetchType.LAZY)
    private List<RouteChangeRequestLineJpaEntity> lines = new ArrayList<>();

    protected RouteChangeRequestJpaEntity() {
    }

    public RouteChangeRequestJpaEntity(UUID id, UUID pricingRequestId, UUID fromRouteId, UUID warehouseId,
                                       String reason, UUID requestedBy, Instant requestedAt) {
        super(id);
        this.pricingRequestId = pricingRequestId;
        this.status = "REQUESTED";
        this.fromRouteId = fromRouteId;
        this.warehouseId = warehouseId;
        this.reason = reason;
        this.requestedBy = requestedBy;
        this.requestedAt = requestedAt;
    }

    /** A line, persisted with the change (cascade). */
    public void addLine(RouteChangeRequestLineJpaEntity line) {
        line.belongTo(this);
        lines.add(line);
    }

    /** What changes after it was asked: its status and the costing, decision or withdrawal, each once. */
    public void apply(String status, UUID costedBy, Instant costedAt, LocalDate costValidUntil, String costNote,
                      Boolean costRose, UUID decidedBy, Instant decidedAt, String decisionNote, UUID appliedRouteId,
                      UUID withdrawnBy, Instant withdrawnAt, String withdrawReason) {
        this.status = status;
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
    }

    public UUID getPricingRequestId() { return pricingRequestId; }
    public String getStatus() { return status; }
    public UUID getFromRouteId() { return fromRouteId; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getReason() { return reason; }
    public UUID getRequestedBy() { return requestedBy; }
    public Instant getRequestedAt() { return requestedAt; }
    public UUID getCostedBy() { return costedBy; }
    public Instant getCostedAt() { return costedAt; }
    public LocalDate getCostValidUntil() { return costValidUntil; }
    public String getCostNote() { return costNote; }
    public Boolean getCostRose() { return costRose; }
    public UUID getDecidedBy() { return decidedBy; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getDecisionNote() { return decisionNote; }
    public UUID getAppliedRouteId() { return appliedRouteId; }
    public UUID getWithdrawnBy() { return withdrawnBy; }
    public Instant getWithdrawnAt() { return withdrawnAt; }
    public String getWithdrawReason() { return withdrawReason; }
    public List<RouteChangeRequestLineJpaEntity> getLines() { return Collections.unmodifiableList(lines); }
}
