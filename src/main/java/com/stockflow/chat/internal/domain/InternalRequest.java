package com.stockflow.chat.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * <b>An internal question</b> (CHAT-HOP-DONG D4): the agent in charge of a conversation, or a supervisor, asks a named
 * colleague something the customer is waiting for - accounting about a payment, the warehouse about stock, production
 * coordination about a print run. "Chờ bộ phận khác" used to be a flag that named nobody and told nobody (F4).
 *
 * <p>The person asked never reads the conversation (16 §2, decided 2026-11-29: accounting, the warehouse manager and
 * production coordination do not read conversations): they read this question and answer it on its own page; the
 * answer comes back into the conversation as an internal note written by them. Only the person asked answers; a
 * question answered or withdrawn does not change; it moves to another conversation only when its own was merged into
 * that one. Each rule is stated again by {@code chat.internal_request}'s CHECKs and {@code tg_internal_request}
 * (V20270210000200).</p>
 */
public final class InternalRequest extends AggregateRoot {

    /** {@code chat.internal_request.question}. */
    public static final int MAX_QUESTION = 2000;
    /** {@code chat.internal_request.answer}. */
    public static final int MAX_ANSWER = 4000;

    /** Why a question was withdrawn ({@code ck_internal_request_withdrawn}). */
    public enum WithdrawReason {
        /** The asker, the agent in charge or a supervisor withdrew it. */
        BY_STAFF,
        /** The conversation was resolved, auto-closed or closed with it still open. */
        CONVERSATION_ENDED,
        /**
         * Its conversation was merged into one where the same person already had an open question (D7 step 5): one
         * open question per person per conversation, so this one cannot follow (V20270210000400).
         */
        MERGED
    }

    /** Everything the aggregate holds, for the repository to store and restore. */
    public record Snapshot(UUID id, UUID conversationId, UUID askedBy, UUID assigneeId, UUID contextId,
                           String question, UUID questionMessageId, InternalRequestStatus status, Instant askedAt,
                           String answer, UUID answeredBy, Instant answeredAt, UUID answerMessageId,
                           UUID withdrawnBy, Instant withdrawnAt, WithdrawReason withdrawnReason, long version) {
    }

    private final UUID id;
    private UUID conversationId;
    private final UUID askedBy;
    private final UUID assigneeId;
    private UUID contextId;
    private final String question;
    private final UUID questionMessageId;
    private InternalRequestStatus status;
    private final Instant askedAt;
    private String answer;
    private UUID answeredBy;
    private Instant answeredAt;
    private UUID answerMessageId;
    private UUID withdrawnBy;
    private Instant withdrawnAt;
    private WithdrawReason withdrawnReason;
    private final long version;

    private InternalRequest(Snapshot s) {
        this.id = Objects.requireNonNull(s.id(), "id");
        this.conversationId = Objects.requireNonNull(s.conversationId(), "conversationId");
        this.askedBy = Objects.requireNonNull(s.askedBy(), "askedBy");
        this.assigneeId = Objects.requireNonNull(s.assigneeId(), "assigneeId");
        this.contextId = s.contextId();
        this.question = Objects.requireNonNull(s.question(), "question");
        this.questionMessageId = s.questionMessageId();
        this.status = Objects.requireNonNull(s.status(), "status");
        this.askedAt = Objects.requireNonNull(s.askedAt(), "askedAt");
        this.answer = s.answer();
        this.answeredBy = s.answeredBy();
        this.answeredAt = s.answeredAt();
        this.answerMessageId = s.answerMessageId();
        this.withdrawnBy = s.withdrawnBy();
        this.withdrawnAt = s.withdrawnAt();
        this.withdrawnReason = s.withdrawnReason();
        this.version = s.version();
    }

    public static InternalRequest restore(Snapshot snapshot) {
        return new InternalRequest(snapshot);
    }

    /**
     * {@code askedBy} asks {@code assigneeId} {@code question} about the conversation (and, optionally, one of its
     * contexts). The question is masked as a message is (16 BR-08: no card or account number typed in the clear).
     *
     * @param questionMessageId the internal note the question was posted as
     * @throws BusinessException {@code VALIDATION_FAILED} for an empty or too long question, or a question to oneself
     */
    public static InternalRequest ask(UUID id, UUID conversationId, UUID askedBy, UUID assigneeId, UUID contextId,
                                      String question, UUID questionMessageId, Instant now) {
        Objects.requireNonNull(assigneeId, "assigneeId");
        if (assigneeId.equals(askedBy)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Nobody asks themselves")
                    .localized("refusal.chat.askSelf");
        }
        return new InternalRequest(new Snapshot(id, conversationId, askedBy, assigneeId, contextId,
                written(question, MAX_QUESTION, "refusal.chat.questionRequired"), questionMessageId,
                InternalRequestStatus.OPEN, now, null, null, null, null, null, null, null, 0));
    }

    /**
     * The person asked answers (D4): only them, only while it is open.
     *
     * @param messageId the internal note the answer was posted as
     * @throws BusinessException {@code CHAT_INTERNAL_REQUEST_CLOSED}; {@code CHAT_NOT_ASSIGNEE}
     *                           ({@code refusal.chat.notAskedOfYou}); {@code VALIDATION_FAILED} for an empty answer
     */
    public void answer(UUID by, String text, UUID messageId, Instant now) {
        requireOpen();
        if (!assigneeId.equals(by)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE, "This question was not asked of you")
                    .localized("refusal.chat.notAskedOfYou");
        }
        this.answer = written(text, MAX_ANSWER, "refusal.chat.answerRequired");
        this.answeredBy = by;
        this.answeredAt = now;
        this.answerMessageId = messageId;
        this.status = InternalRequestStatus.ANSWERED;
    }

    /**
     * The question no longer needs an answer: withdrawn by staff, or by the conversation ending (D4). Whether
     * {@code by} may withdraw it is the caller's rule (the asker, the agent in charge or a supervisor).
     *
     * @throws BusinessException {@code CHAT_INTERNAL_REQUEST_CLOSED}
     */
    public void withdraw(UUID by, WithdrawReason reason, Instant now) {
        requireOpen();
        this.withdrawnBy = by;
        this.withdrawnAt = now;
        this.withdrawnReason = Objects.requireNonNull(reason, "reason");
        this.status = InternalRequestStatus.WITHDRAWN;
    }

    /** Its conversation was merged into {@code conversation} (D7 step 5): it follows, its context remapped. */
    public void moveTo(UUID conversation, UUID context) {
        requireOpen();
        this.conversationId = Objects.requireNonNull(conversation, "conversation");
        this.contextId = context;
    }

    public boolean isOpen() {
        return status == InternalRequestStatus.OPEN;
    }

    private void requireOpen() {
        if (status != InternalRequestStatus.OPEN) {
            throw new BusinessException(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
        }
    }

    private static String written(String text, int max, String refusal) {
        String said = text == null ? "" : text.strip();
        if (said.isEmpty() || said.length() > max) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Between 1 and " + max + " characters")
                    .localized(refusal, max);
        }
        return SensitiveData.mask(said);
    }

    public Snapshot snapshot() {
        return new Snapshot(id, conversationId, askedBy, assigneeId, contextId, question, questionMessageId, status,
                askedAt, answer, answeredBy, answeredAt, answerMessageId, withdrawnBy, withdrawnAt, withdrawnReason,
                version);
    }

    public UUID id() { return id; }
    public UUID conversationId() { return conversationId; }
    public UUID askedBy() { return askedBy; }
    public UUID assigneeId() { return assigneeId; }
    public UUID contextId() { return contextId; }
    public String question() { return question; }
    public UUID questionMessageId() { return questionMessageId; }
    public InternalRequestStatus status() { return status; }
    public Instant askedAt() { return askedAt; }
    public String answer() { return answer; }
    public UUID answeredBy() { return answeredBy; }
    public Instant answeredAt() { return answeredAt; }
    public UUID answerMessageId() { return answerMessageId; }
    public UUID withdrawnBy() { return withdrawnBy; }
    public Instant withdrawnAt() { return withdrawnAt; }
    public WithdrawReason withdrawnReason() { return withdrawnReason; }
    public long version() { return version; }
}
