package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Exception evidence is closed, never deleted, when integrity is restored. The one exception: V20261108000500 archived and
 * removed the open DESIGN_MISMATCH holds when the design check left packing, as nobody resolved them.
 */
@Entity
@Table(name = "order_hold", schema = "ordering")
public class OrderHoldJpaEntity extends BaseEntity {
    @Column(name = "order_id", nullable = false, updatable = false) private UUID orderId;
    @Column(name = "reason", nullable = false, updatable = false, length = 64) private String reason;
    @Column(name = "raised_at", nullable = false, updatable = false) private Instant raisedAt;
    @Column(name = "resolved_at") private Instant resolvedAt;
    @Column(name = "resolved_by") private UUID resolvedBy;
    @Column(name = "resolution_note", length = 1000) private String resolutionNote;
    /** Review lifecycle M2: suspended under a DELIVERY_FAILED hold - open, but not the hold the order stands on. */
    @Column(name = "suspended_at") private Instant suspendedAt;
    protected OrderHoldJpaEntity() { }
    /** V20261021000100: what the coordinator wrote when raising it, and who raised it (null: the system). */
    @Column(name = "note", length = 1000, updatable = false) private String note;
    @Column(name = "raised_by", updatable = false) private UUID raisedBy;
    public OrderHoldJpaEntity(UUID id, UUID orderId, String reason, Instant raisedAt) {
        this(id, orderId, reason, raisedAt, null, null);
    }
    public OrderHoldJpaEntity(UUID id, UUID orderId, String reason, Instant raisedAt, String note, UUID raisedBy) {
        super(id); this.orderId = orderId; this.reason = reason; this.raisedAt = raisedAt;
        this.note = note == null || note.isBlank() ? null : note.trim(); this.raisedBy = raisedBy;
    }
    public String getNote() { return note; }
    public UUID getRaisedBy() { return raisedBy; }
    public UUID getOrderId() { return orderId; }
    public String getReason() { return reason; }
    public Instant getRaisedAt() { return raisedAt; }
    public Instant getResolvedAt() { return resolvedAt; }
    public UUID getResolvedBy() { return resolvedBy; }
    public Instant getSuspendedAt() { return suspendedAt; }
    /** Suspended under the order's failed-delivery hold, from {@code at} (never before it was raised). */
    public OrderHoldJpaEntity suspend(Instant at) {
        if (suspendedAt == null && resolvedAt == null) { suspendedAt = at.isBefore(raisedAt) ? raisedAt : at; }
        return this;
    }
    /** The order stands on this hold again (a redelivery restored it). */
    public void restore() { suspendedAt = null; }
    public void resolve(UUID actor, String note, Instant now) {
        if (resolvedAt != null) { return; }
        if (note == null || note.isBlank()) { throw new IllegalArgumentException("A hold resolution needs evidence"); }
        resolvedBy = actor; resolutionNote = note; resolvedAt = now;
    }
}
