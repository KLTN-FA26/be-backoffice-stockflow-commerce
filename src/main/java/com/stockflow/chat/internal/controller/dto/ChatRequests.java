package com.stockflow.chat.internal.controller.dto;

import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ConversationStatus;

import java.util.List;
import java.util.UUID;

/**
 * The chat's request bodies.
 *
 * <p>Deliberately without bean-validation annotations: every chat endpoint first decides <i>who</i> may call it - a
 * staff endpoint refuses a portal account (403), a customer endpoint answers 404 for a conversation that is not theirs
 * - and only then <i>what</i> they sent. Bean validation would run before the handler and answer a customer probing a
 * staff endpoint with a 400 describing the body; the service validates instead (VALIDATION_FAILED) after the caller is
 * settled. {@code PermissionMatrixTest} probes exactly this.</p>
 */
public final class ChatRequests {

    private ChatRequests() {
    }

    /**
     * The customer opens a conversation from the page they are on.
     *
     * @param contextKind     with {@code contextId}: the document of the page (a product, their SKU, design, quote,
     *                        order, contract, production order or invoice); both null for "Chat with Sales"
     * @param text            the first message; may be null
     * @param clientMessageId the client's own id of that first message, so a retried open does not post it twice
     * @param fresh           "Cuộc trò chuyện mới" (CHAT-HOP-DONG D2): always a new conversation, with a subject of
     *                        3-120 characters; absent or false reuses an open one
     */
    public record OpenConversation(String subject, ContextKind contextKind, UUID contextId, String text,
                                   String clientMessageId, Boolean fresh) {
    }

    /** Sales open a conversation with a customer, about a document of theirs or none. */
    public record StaffOpenConversation(UUID customerId, String subject, ContextKind contextKind, UUID contextId,
                                        String text, String clientMessageId) {
    }

    /**
     * A text message.
     *
     * @param clientMessageId the client's own id of the message (letters, digits, {@code . _ : -}, up to 64): a retried
     *                        send with the same id is the same message. A UUID is a good choice.
     * @param contextId       staff only: the conversation's context the answer is about
     * @param cannedResponseId staff only: send this saved reply, its variables filled in by the server, instead of text
     * @param replyToId       chat by deal: the message of the conversation this one quotes; its deal, when it has one,
     *                        is this one's
     * @param deal            chat by deal: the deal's key (or the id of a quote or an order of it), or {@code DESIGN};
     *                        used when the message quoted has no deal
     */
    public record SendMessage(String text, String clientMessageId, UUID contextId, UUID cannedResponseId,
                              UUID replyToId, String deal) {
    }

    /** Chat by deal: the deal (its key, the id of a quote or an order of it, or {@code DESIGN}) to tag a message with. */
    public record TagDeal(String deal) {
    }

    /** A message's new text (its author, within the edit window). */
    /** Sales move a message into a design project's conversation (design §7.0). */
    public record MoveMessage(UUID projectId) {
    }

    public record EditMessage(String text) {
    }

    /**
     * An action on a card: {@code ACCEPT} (version, cartons per quote line id), {@code REQUEST_CHANGES} (note),
     * {@code APPROVE}, {@code REQUEST_REPRINT} (note, required), {@code RATE} (score 1-5, comment) for the customer.
     * Sales take no server action on a card (a quote request's {@code CONFIRM_REQUEST} is the back office's
     * navigation).
     */
    public record CardAction(String action, Long version, java.util.Map<UUID, Integer> cartons, String note,
                             Integer score, String comment,
                             @io.swagger.v3.oas.annotations.media.Schema(description = "D137: with APPROVE or "
                                     + "REQUEST_REPRINT on a print sample card, the one SKU (production-order line) "
                                     + "answered; null answers every SKU of the round still waiting")
                             UUID productionOrderLineId) {
    }

    /** Sales send the transfer details of one installment of the customer's; {@code reminder} for an overdue one. */
    public record TransferDetails(UUID installmentId, Boolean reminder) {
    }

    /** The customer's rating of a resolved conversation: 1 to 5 stars, an optional comment. */
    public record Rate(Integer score, String comment) {
    }

    /**
     * A saved reply. {@code shared}: for every agent (a chat supervisor's to write); {@code version}: the one read, on
     * an update.
     */
    public record CannedResponse(String title, String body, String shortcut, String category, Boolean shared,
                                 Long version) {
    }

    /** An internal note, naming the staff it mentions; quoting a message and of a deal as {@link SendMessage}. */
    public record InternalNote(String text, List<UUID> mentions, String clientMessageId, UUID contextId,
                               UUID replyToId, String deal) {
    }

    /** Read up to this message's sequence; the newest when null. */
    public record MarkRead(Long seq) {
    }

    /** Give the conversation to this agent (assign one nobody has, or transfer). */
    public record Assign(UUID agentId, String note) {
    }

    /**
     * A move of the conversation: {@code WAITING_ON_CUSTOMER}, {@code WAITING_ON_INTERNAL} (with a question inline, or
     * one already open: CHAT-HOP-DONG D4), {@code ESCALATED} (reason and {@code targetUserId}, a chat supervisor, both
     * required: D6), {@code RESOLVED} or {@code ACTIVE}.
     */
    public record ChangeStatus(ConversationStatus status, String reason, UUID targetUserId,
                               InternalQuestion internalRequest) {
    }

    /** An internal question asked inline with the move to WAITING_ON_INTERNAL (D4). */
    public record InternalQuestion(UUID assigneeId, String question, UUID contextId) {
    }

    /**
     * An internal question to ask (D4): whom (a holder of {@code chat-internal-requests:UPDATE}), what (1-2000
     * characters), about which of the conversation's documents, and whether the conversation waits on it (default
     * true).
     */
    public record AskInternal(UUID assigneeId, String question, UUID contextId,
                              @com.fasterxml.jackson.annotation.JsonProperty("wait") Boolean waitOnIt) {
    }

    /** The answer of the person asked (1-4000 characters). */
    public record AnswerInternal(String text) {
    }

    /** Merge this conversation into {@code targetId} (D7). */
    public record Merge(UUID targetId, String note) {
    }

    /** Remind the agent at {@code until} (D8): 5 minutes to 30 days from now. */
    public record Snooze(java.time.Instant until) {
    }

    /** A document of the conversation's customer to attach to it. */
    public record AttachContext(ContextKind kind, UUID id) {
    }

    /** A typing signal over the socket. */
    public record Typing(boolean typing) {
    }
}
