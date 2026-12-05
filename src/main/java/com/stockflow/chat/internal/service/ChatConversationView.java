package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationStatus;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A conversation as a list row or a detail page shows it, to the customer or to the staff. Fields only the staff see
 * are null in a customer's view: the escalation reason, the moves open to the caller.
 *
 * @param nextStatuses        the statuses the staff caller may ask for from here (16 §5): none unless they are in charge
 *                            of it (the agent assigned, or a chat supervisor), and from ESCALATED only for a supervisor;
 *                            null for a customer. In the staff queue's realtime row, which is everyone's, they are the
 *                            agent in charge's
 * @param agentOnline         whether the agent in charge has the back office open now (16 §4.1 step 3)
 * @param firstResponseOverdue whether the first answer is late (BR-09); the queue shows it first
 * @param resolutionDueAt     when the conversation is to be resolved (BR-09, {@code stockflow.chat.resolution-target}
 *                            working days after the customer asked, again after they reopened it); staff only - the
 *                            customer is promised an answer, not a deadline the staff set themselves - null otherwise
 * @param resolutionOverdue   whether it is past that and not resolved; the queue shows it first too; staff only
 * @param lastSeq             the sequence of the newest message the caller may see
 * @param unread              how many of those the caller has not read
 * @param lastMessage         the newest message the caller may see; null when none
 * @param contexts            what it is about; in a list row without labels, on the detail page with them
 * @param readMarkers         how far each participant has read; detail page only
 * @param withinBusinessHours whether Sales are at work now (16 §4.1 step 3)
 * @param expectedResponseAt  when the customer can expect an answer: the first answer's due time while none came, or
 *                            the next opening outside business hours; null when nothing is awaited
 * @param canRate             whether the customer may rate it now (resolved, not rated yet)
 * @param csatScore           the customer's rating, 1-5; null until rated
 * @param csatComment         their comment; staff only
 * @param canReply            whether the staff caller may act for the conversation towards the customer now: answer it,
 *                            send transfer details, act on a card (a card's {@code staffActions} are the card's own and
 *                            open only to a caller who may reply). False for a colleague who only watches; null for a
 *                            customer and in the staff queue's realtime row, which is no one's in particular
 * @param canClaim            whether the staff caller may take it now (nobody has it); null as {@code canReply}
 * @param canAssign           whether the staff caller may hand it to someone ({@code POST .../assignment}): a chat
 *                            supervisor, or the agent in charge their own; null as {@code canReply}
 * @param priority            whether it is back in the queue because its agent's account was locked or disabled
 *                            (BR-S08, 16 BR-14): shown first in the queue; false once someone has it, and always for a
 *                            customer
 * @param modifiedOrCreatedAt when the conversation last changed, the sort key of the staff queue ({@code coalesce(last_modified_at, created_at)}); staff only, so a client orders rows and live updates exactly as the server lists them
 * @param modifiedOrCreatedAt when the conversation last changed - the sort key of the staff queue
 *                            ({@code coalesce(last_modified_at, created_at)}), so a client orders rows and live updates
 *                            exactly as the server lists them; staff only
 * @param handling            how the conversation is being handled (CHAT-HOP-DONG §3.4), its fields written at the top
 *                            level of the JSON beside the others
 */
public record ChatConversationView(UUID id, UUID customerId, String customerName, String subject,
                                   ConversationStatus status, Set<ConversationStatus> nextStatuses,
                                   UUID assignedAgentId, String assignedAgentName, boolean agentOnline,
                                   String escalationReason, Instant firstResponseDueAt, Instant firstRespondedAt,
                                   boolean firstResponseOverdue, Instant resolutionDueAt, boolean resolutionOverdue,
                                   Instant reopenUntil, UUID continuedFromId,
                                   Instant createdAt, Instant lastMessageAt, long lastSeq, long unread,
                                   ChatMessageView lastMessage, List<Context> contexts,
                                   List<ChatReadMarkerView> readMarkers, boolean withinBusinessHours,
                                   Instant expectedResponseAt, Instant resolvedAt, boolean canRate, Integer csatScore,
                                   String csatComment, Instant csatSubmittedAt, Boolean canReply, Boolean canClaim,
                                   Boolean canAssign, boolean priority, Instant modifiedOrCreatedAt,
                                   @JsonUnwrapped Handling handling) {

    /**
     * The fields of the chat overhaul (CHAT-HOP-DONG §3.4). All nullable or defaulted, so a client written before them
     * reads the rest unchanged; the staff-only ones are null in a customer's view, and the caller's own {@code can*}
     * are null in the staff queue's realtime row, which is no one's in particular.
     *
     * @param general              the customer's general conversation, of no project (design §7.0)
     * @param project              the design project it is the conversation of, {@code {id, name}}; null for the
     *                             general one (design §7.0)
     * @param latestStatus         the newest card in it still waiting on someone - a quote to accept, a contract to
     *                             sign, a transfer to make; null when none waits (design §7.0)
     * @param waitingOn            whom it waits on now (D12.1)
     * @param waitingSince         since when
     * @param waitingFor           the person waited for, when one is known; staff only
     * @param awaitingReplySince   the first unanswered customer message (D12.1); staff only
     * @param customerCode         the customer's code; staff only
     * @param escalatedToId        the supervisor it was escalated to (D6); staff only, with the name and time
     * @param snoozedUntil         the agent's reminder (D8); staff only
     * @param snoozedByMe          whether that reminder is the caller's; staff only
     * @param openInternalRequests how many internal questions are open (D4); staff only
     * @param mergedIntoId         the conversation it was merged into (D7)
     * @param mergedFrom           the conversations merged into it; detail only
     * @param reused               on the customer's open only: an open conversation was reused (D2)
     * @param canSnooze            the staff caller may snooze it (D8)
     * @param canMerge             the staff caller may merge it into another (D7): false since a merge stays inside
     *                             one project (audit round 2 C1) and a project has one open conversation
     * @param canReopen            the staff caller may reopen it, or continue it in a new one past its window (D9)
     * @param canTakeOver          the staff caller, a supervisor who may not answer it, may take it over (D6.3)
     * @param canAskInternal       the staff caller may ask a colleague about it (D4)
     * @param messageNotSent       on the staff's open only: why the first message given was not posted into the open
     *                             conversation it reused - {@code NOT_ASSIGNEE} when someone else answers it (audit
     *                             round 2 C5: the open itself is not refused for that); null when it was posted or
     *                             none was given
     */
    public record Handling(boolean general, Conversation.WaitingOn waitingOn, Instant waitingSince,
                           Person waitingFor, Instant awaitingReplySince, String customerCode, UUID escalatedToId,
                           String escalatedToName, Instant escalatedAt, Instant snoozedUntil, Boolean snoozedByMe,
                           Integer openInternalRequests, UUID mergedIntoId, List<MergedFrom> mergedFrom, Boolean reused,
                           Boolean canSnooze, Boolean canMerge, Boolean canReopen, Boolean canTakeOver,
                           Boolean canAskInternal, Project project, LatestStatus latestStatus,
                           String messageNotSent) {

        public Handling(boolean general, Conversation.WaitingOn waitingOn, Instant waitingSince, Person waitingFor,
                        Instant awaitingReplySince, String customerCode, UUID escalatedToId, String escalatedToName,
                        Instant escalatedAt, Instant snoozedUntil, Boolean snoozedByMe, Integer openInternalRequests,
                        UUID mergedIntoId, List<MergedFrom> mergedFrom, Boolean reused, Boolean canSnooze,
                        Boolean canMerge, Boolean canReopen, Boolean canTakeOver, Boolean canAskInternal,
                        Project project, LatestStatus latestStatus) {
            this(general, waitingOn, waitingSince, waitingFor, awaitingReplySince, customerCode, escalatedToId,
                    escalatedToName, escalatedAt, snoozedUntil, snoozedByMe, openInternalRequests, mergedIntoId,
                    mergedFrom, reused, canSnooze, canMerge, canReopen, canTakeOver, canAskInternal, project,
                    latestStatus, null);
        }

        Handling withMergedFrom(List<MergedFrom> sources) {
            return new Handling(general, waitingOn, waitingSince, waitingFor, awaitingReplySince, customerCode,
                    escalatedToId, escalatedToName, escalatedAt, snoozedUntil, snoozedByMe, openInternalRequests,
                    mergedIntoId, sources, reused, canSnooze, canMerge, canReopen, canTakeOver, canAskInternal,
                    project, latestStatus, messageNotSent);
        }

        Handling withReused(boolean wasReused) {
            return new Handling(general, waitingOn, waitingSince, waitingFor, awaitingReplySince, customerCode,
                    escalatedToId, escalatedToName, escalatedAt, snoozedUntil, snoozedByMe, openInternalRequests,
                    mergedIntoId, mergedFrom, wasReused, canSnooze, canMerge, canReopen, canTakeOver, canAskInternal,
                    project, latestStatus, messageNotSent);
        }

        Handling withMessageNotSent(String why) {
            return new Handling(general, waitingOn, waitingSince, waitingFor, awaitingReplySince, customerCode,
                    escalatedToId, escalatedToName, escalatedAt, snoozedUntil, snoozedByMe, openInternalRequests,
                    mergedIntoId, mergedFrom, reused, canSnooze, canMerge, canReopen, canTakeOver, canAskInternal,
                    project, latestStatus, why);
        }
    }

    /** The design project a conversation is about (design §7.0). */
    public record Project(UUID id, String name) {
    }

    /**
     * The newest card of a conversation still waiting on someone (design §7.0: a quote to accept, a contract to sign),
     * for the list to show under the conversation's name.
     *
     * @param cardKind the card's kind, e.g. {@code QUOTE}, {@code CONTRACT}, {@code PAYMENT_INFO}
     * @param status   its document's status as the card shows it ({@code payload.status}); null when it shows none
     * @param number   its document's number as the card shows it (quote, contract, order number, RMA ...); null when
     *                 it shows none
     */
    public record LatestStatus(String cardKind, String status, String number, UUID messageId, long seq,
                               Instant sentAt) {
    }

    /** A staff member, by display name. */
    public record Person(UUID userId, String name) {
    }

    /** A conversation merged into this one (D7): its messages stay there, read through this one. */
    public record MergedFrom(UUID id, String subject, Instant createdAt, Instant mergedAt, long lastSeq) {
    }

    /** The same view, saying whether the customer's open reused an open conversation (D2). */
    public ChatConversationView withReused(boolean wasReused) {
        return withHandling(handling.withReused(wasReused));
    }

    /** The same view, saying why the staff's first message was not posted into the conversation reused (C5). */
    public ChatConversationView withMessageNotSent(String why) {
        return withHandling(handling.withMessageNotSent(why));
    }

    ChatConversationView withHandling(Handling next) {
        return new ChatConversationView(id, customerId, customerName, subject, status, nextStatuses, assignedAgentId,
                assignedAgentName, agentOnline, escalationReason, firstResponseDueAt, firstRespondedAt,
                firstResponseOverdue, resolutionDueAt, resolutionOverdue, reopenUntil, continuedFromId, createdAt,
                lastMessageAt, lastSeq, unread, lastMessage, contexts, readMarkers, withinBusinessHours,
                expectedResponseAt, resolvedAt, canRate, csatScore, csatComment, csatSubmittedAt, canReply, canClaim,
                canAssign, priority, modifiedOrCreatedAt, next);
    }

    /**
     * A document the conversation is about.
     *
     * @param refId  the document's id (for a customer's SKU, its {@code product.customer_skus} id)
     * @param label  its number or name (quote, order, contract number; design name); null in list rows
     * @param status its own status in its module; null in list rows
     * @param productId the product of a PRODUCT or VARIANT context - with {@code refId}, the back-office's variant page
     *                  {@code /products/{productId}/variants/{refId}}; null for other documents and in list rows
     * @param sku       a VARIANT's SKU, shown with its name; null otherwise and in list rows
     * @param slug      a VARIANT's storefront slug: the customer's link {@code /catalog/variants/{slug}}; null otherwise
     *                  and in list rows
     */
    public record Context(UUID id, ContextKind kind, UUID refId, boolean primary, String label, String status,
                          UUID productId, String sku, String slug, Instant attachedAt) {
    }
}
