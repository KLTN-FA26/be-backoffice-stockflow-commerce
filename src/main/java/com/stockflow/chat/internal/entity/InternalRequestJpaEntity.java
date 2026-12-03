package com.stockflow.chat.internal.entity;

import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestStatus;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of {@code chat.internal_request} (V20270210000200, CHAT-HOP-DONG D4). Not the domain model: the adapter
 * copies an {@code InternalRequest.Snapshot} in and out. Who asked whom what, and when, is not updatable, as
 * {@code tg_internal_request} requires.
 */
@Entity
@Table(name = "internal_request", schema = "chat")
public class InternalRequestJpaEntity extends BaseEntity {

    @Column(name = "conversation_id", nullable = false)
    private UUID conversationId;

    @Column(name = "asked_by", nullable = false, updatable = false)
    private UUID askedBy;

    @Column(name = "assignee_id", nullable = false, updatable = false)
    private UUID assigneeId;

    @Column(name = "context_id")
    private UUID contextId;

    @Column(name = "question", nullable = false, length = 2000, updatable = false)
    private String question;

    @Column(name = "question_message_id", updatable = false)
    private UUID questionMessageId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private InternalRequestStatus status;

    @Column(name = "asked_at", nullable = false, updatable = false)
    private Instant askedAt;

    @Column(name = "answer", length = 4000)
    private String answer;

    @Column(name = "answered_by")
    private UUID answeredBy;

    @Column(name = "answered_at")
    private Instant answeredAt;

    @Column(name = "answer_message_id")
    private UUID answerMessageId;

    @Column(name = "withdrawn_by")
    private UUID withdrawnBy;

    @Column(name = "withdrawn_at")
    private Instant withdrawnAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "withdrawn_reason", length = 24)
    private InternalRequest.WithdrawReason withdrawnReason;

    protected InternalRequestJpaEntity() {
    }

    public InternalRequestJpaEntity(UUID id, UUID askedBy, UUID assigneeId, String question, UUID questionMessageId,
                                    Instant askedAt) {
        super(id);
        this.askedBy = askedBy;
        this.assigneeId = assigneeId;
        this.question = question;
        this.questionMessageId = questionMessageId;
        this.askedAt = askedAt;
    }

    /** Copies the aggregate's changeable state in. */
    public void apply(UUID conversationId, UUID contextId, InternalRequestStatus status, String answer,
                      UUID answeredBy, Instant answeredAt, UUID answerMessageId, UUID withdrawnBy,
                      Instant withdrawnAt, InternalRequest.WithdrawReason withdrawnReason) {
        this.conversationId = conversationId;
        this.contextId = contextId;
        this.status = status;
        this.answer = answer;
        this.answeredBy = answeredBy;
        this.answeredAt = answeredAt;
        this.answerMessageId = answerMessageId;
        this.withdrawnBy = withdrawnBy;
        this.withdrawnAt = withdrawnAt;
        this.withdrawnReason = withdrawnReason;
    }

    public UUID getConversationId() { return conversationId; }
    public UUID getAskedBy() { return askedBy; }
    public UUID getAssigneeId() { return assigneeId; }
    public UUID getContextId() { return contextId; }
    public String getQuestion() { return question; }
    public UUID getQuestionMessageId() { return questionMessageId; }
    public InternalRequestStatus getStatus() { return status; }
    public Instant getAskedAt() { return askedAt; }
    public String getAnswer() { return answer; }
    public UUID getAnsweredBy() { return answeredBy; }
    public Instant getAnsweredAt() { return answeredAt; }
    public UUID getAnswerMessageId() { return answerMessageId; }
    public UUID getWithdrawnBy() { return withdrawnBy; }
    public Instant getWithdrawnAt() { return withdrawnAt; }
    public InternalRequest.WithdrawReason getWithdrawnReason() { return withdrawnReason; }
}
