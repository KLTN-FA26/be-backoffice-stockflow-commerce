package com.stockflow.chat.internal.entity;

import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.SenderType;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of {@code chat.conversation}. Not the domain model: {@code ConversationRepositoryAdapter} copies a
 * {@code Conversation.Snapshot} in and out. The columns that never change after the insert are not updatable, as the
 * lifecycle trigger requires.
 */
@Entity
@Table(name = "conversation", schema = "chat")
public class ConversationJpaEntity extends BaseEntity {

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Column(name = "order_id", updatable = false)
    private UUID orderId;

    @Column(name = "subject", length = 300, updatable = false)
    private String subject;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ConversationStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "opened_by_type", nullable = false, length = 16, updatable = false)
    private SenderType openedByType;

    @Column(name = "opened_by", updatable = false)
    private UUID openedBy;

    @Column(name = "assigned_agent_id")
    private UUID assignedAgentId;

    @Column(name = "assigned_at")
    private Instant assignedAt;

    @Column(name = "status_changed_at", nullable = false)
    private Instant statusChangedAt;

    @Column(name = "first_response_due_at")
    private Instant firstResponseDueAt;

    @Column(name = "first_responded_at")
    private Instant firstRespondedAt;

    @Column(name = "first_response_alerted_at")
    private Instant firstResponseAlertedAt;

    @Column(name = "resolution_due_at")
    private Instant resolutionDueAt;

    @Column(name = "resolution_alerted_at")
    private Instant resolutionAlertedAt;

    @Column(name = "escalation_reason", length = 1000)
    private String escalationReason;

    @Column(name = "escalated_to_id")
    private UUID escalatedToId;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "resolved_by")
    private UUID resolvedBy;

    @Column(name = "auto_closed_at")
    private Instant autoClosedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "reopen_until")
    private Instant reopenUntil;

    @Column(name = "last_customer_message_at")
    private Instant lastCustomerMessageAt;

    @Column(name = "last_message_at")
    private Instant lastMessageAt;

    @Column(name = "last_message_seq", nullable = false)
    private long lastMessageSeq;

    @Column(name = "csat_score")
    private Short csatScore;

    @Column(name = "csat_comment", length = 2000)
    private String csatComment;

    @Column(name = "csat_submitted_at")
    private Instant csatSubmittedAt;

    @Column(name = "continued_from_id", updatable = false)
    private UUID continuedFromId;

    @Column(name = "merged_into_id")
    private UUID mergedIntoId;

    @Column(name = "requeued_at")
    private Instant requeuedAt;

    /**
     * The general conversation, of no project: {@code project_id IS NULL}, stated again as
     * {@code ck_conversation_general_project} so the older readers of the flag stay right (design §7.0).
     */
    @Column(name = "general", nullable = false, updatable = false)
    private boolean general;

    /** The design project it is the conversation of (design §7.0); null for the general one. Never changed. */
    @Column(name = "project_id", updatable = false)
    private UUID projectId;

    @Column(name = "awaiting_reply_since")
    private Instant awaitingReplySince;

    @Column(name = "escalated_at")
    private Instant escalatedAt;

    @Column(name = "snoozed_until")
    private Instant snoozedUntil;

    @Column(name = "snoozed_by")
    private UUID snoozedBy;

    @Column(name = "merged_at")
    private Instant mergedAt;

    @Column(name = "merged_by")
    private UUID mergedBy;

    protected ConversationJpaEntity() {
    }

    public ConversationJpaEntity(UUID id, UUID customerId, UUID orderId, String subject, SenderType openedByType,
                                 UUID openedBy, UUID continuedFromId, UUID projectId) {
        super(id);
        this.projectId = projectId;
        this.general = projectId == null;
        this.customerId = customerId;
        this.orderId = orderId;
        this.subject = subject;
        this.openedByType = openedByType;
        this.openedBy = openedBy;
        this.continuedFromId = continuedFromId;
    }

    /** Copies the aggregate's changeable state in. */
    /** Stamps the row as changed at {@code at} though no column of its own did; never moves the stamp back. */
    public void touchedAt(Instant at) {
        touch(at);
    }

    public void apply(ConversationStatus status, UUID assignedAgentId, Instant assignedAt, Instant statusChangedAt,
                      Instant firstResponseDueAt, Instant firstRespondedAt, Instant firstResponseAlertedAt,
                      Instant resolutionDueAt, Instant resolutionAlertedAt, String escalationReason,
                      UUID escalatedToId, Instant resolvedAt, UUID resolvedBy, Instant autoClosedAt, Instant closedAt,
                      Instant reopenUntil, Instant lastCustomerMessageAt, Instant lastMessageAt, long lastMessageSeq,
                      Integer csatScore, String csatComment, Instant csatSubmittedAt, UUID mergedIntoId,
                      Instant requeuedAt, Instant awaitingReplySince, Instant escalatedAt, Instant snoozedUntil,
                      UUID snoozedBy, Instant mergedAt, UUID mergedBy) {
        this.awaitingReplySince = awaitingReplySince;
        this.escalatedAt = escalatedAt;
        this.snoozedUntil = snoozedUntil;
        this.snoozedBy = snoozedBy;
        this.mergedAt = mergedAt;
        this.mergedBy = mergedBy;
        this.status = status;
        this.assignedAgentId = assignedAgentId;
        this.assignedAt = assignedAt;
        this.statusChangedAt = statusChangedAt;
        this.firstResponseDueAt = firstResponseDueAt;
        this.firstRespondedAt = firstRespondedAt;
        this.firstResponseAlertedAt = firstResponseAlertedAt;
        this.resolutionDueAt = resolutionDueAt;
        this.resolutionAlertedAt = resolutionAlertedAt;
        this.escalationReason = escalationReason;
        this.escalatedToId = escalatedToId;
        this.resolvedAt = resolvedAt;
        this.resolvedBy = resolvedBy;
        this.autoClosedAt = autoClosedAt;
        this.closedAt = closedAt;
        this.reopenUntil = reopenUntil;
        this.lastCustomerMessageAt = lastCustomerMessageAt;
        this.lastMessageAt = lastMessageAt;
        this.lastMessageSeq = lastMessageSeq;
        this.csatScore = csatScore == null ? null : csatScore.shortValue();
        this.csatComment = csatComment;
        this.csatSubmittedAt = csatSubmittedAt;
        this.mergedIntoId = mergedIntoId;
        this.requeuedAt = requeuedAt;
    }

    public UUID getCustomerId() { return customerId; }
    public UUID getOrderId() { return orderId; }
    public String getSubject() { return subject; }
    public ConversationStatus getStatus() { return status; }
    public SenderType getOpenedByType() { return openedByType; }
    public UUID getOpenedBy() { return openedBy; }
    public UUID getAssignedAgentId() { return assignedAgentId; }
    public Instant getAssignedAt() { return assignedAt; }
    public Instant getStatusChangedAt() { return statusChangedAt; }
    public Instant getFirstResponseDueAt() { return firstResponseDueAt; }
    public Instant getFirstRespondedAt() { return firstRespondedAt; }
    public Instant getFirstResponseAlertedAt() { return firstResponseAlertedAt; }
    public Instant getResolutionDueAt() { return resolutionDueAt; }
    public Instant getResolutionAlertedAt() { return resolutionAlertedAt; }
    public String getEscalationReason() { return escalationReason; }
    public UUID getEscalatedToId() { return escalatedToId; }
    public Instant getResolvedAt() { return resolvedAt; }
    public UUID getResolvedBy() { return resolvedBy; }
    public Instant getAutoClosedAt() { return autoClosedAt; }
    public Instant getClosedAt() { return closedAt; }
    public Instant getReopenUntil() { return reopenUntil; }
    public Instant getLastCustomerMessageAt() { return lastCustomerMessageAt; }
    public Instant getLastMessageAt() { return lastMessageAt; }
    public long getLastMessageSeq() { return lastMessageSeq; }
    public Short getCsatScore() { return csatScore; }
    public String getCsatComment() { return csatComment; }
    public Instant getCsatSubmittedAt() { return csatSubmittedAt; }
    public UUID getContinuedFromId() { return continuedFromId; }
    public UUID getMergedIntoId() { return mergedIntoId; }
    public Instant getRequeuedAt() { return requeuedAt; }
    public boolean isGeneral() { return general; }
    public UUID getProjectId() { return projectId; }
    public Instant getAwaitingReplySince() { return awaitingReplySince; }
    public Instant getEscalatedAt() { return escalatedAt; }
    public Instant getSnoozedUntil() { return snoozedUntil; }
    public UUID getSnoozedBy() { return snoozedBy; }
    public Instant getMergedAt() { return mergedAt; }
    public UUID getMergedBy() { return mergedBy; }
}
