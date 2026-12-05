package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationEventType;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.DealTag;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * Sales tag a message of no deal afterwards (chat by deal, option A of 2026-12-05): a customer's question written
 * before anyone chose a deal, a file sent with no chip on. Only the label is added ({@link ChatMessage#tagged}); what
 * was said, by whom and when never changes, and a tag is never taken off or changed again - the owner's decision keeps
 * it minimal, and {@code tg_message_immutable} refuses it anyway.
 *
 * <p>Who may: whoever steers the conversation - its agent in charge or a chat supervisor - as for any write that
 * changes what the customer is shown ({@link ChatMessageMoves} likewise); a portal account never. Logged as
 * {@code MESSAGE_TAGGED} and audited; both sides are told the message changed.</p>
 *
 * <p><b>Lock order</b>: the conversation {@code FOR UPDATE} → the message row, the order module's reads (plain) after
 * the lock - the order of any conversation write ({@code chat/package-info.java}). The conversation is not stamped as
 * changed: a label moves nothing in the queue.</p>
 */
@Service
@Transactional
public class MessageDealTagging {

    private final ChatCallers callers;
    private final ChatAccess access;
    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ConversationWriter writer;
    private final ChatDeals deals;
    private final ChatViews views;
    private final ChatBroadcaster broadcaster;
    private final Clock clock;

    public MessageDealTagging(ChatCallers callers, ChatAccess access, ConversationRepository conversations,
                              ChatMessageRepository messages, ConversationWriter writer, ChatDeals deals,
                              ChatViews views, ChatBroadcaster broadcaster, Clock clock) {
        this.callers = callers;
        this.access = access;
        this.conversations = conversations;
        this.messages = messages;
        this.writer = writer;
        this.deals = deals;
        this.views = views;
        this.broadcaster = broadcaster;
        this.clock = clock;
    }

    /**
     * Tags {@code messageId} of {@code conversationId} with {@code deal}: its key, the id of a quote or an order of it,
     * or {@code DESIGN}. The same tag again answers the message as it is, changing nothing.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} for a conversation the caller may not read;
     *                           {@code CHAT_MESSAGE_NOT_FOUND} for a message not in it; {@code CHAT_NOT_ASSIGNEE};
     *                           {@code VALIDATION_FAILED} for no deal named ({@code refusal.chat.dealRequired}) or a
     *                           message that is not a person's ({@code refusal.chat.tagKind});
     *                           {@code CHAT_DEAL_NOT_FOUND}; {@code CHAT_MESSAGE_ALREADY_TAGGED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "chat-message", resourceId = "#messageId")
    public ChatMessageView tag(CurrentUser user, UUID conversationId, UUID messageId, String deal) {
        Actor staff = callers.staff(user);
        Conversation c = writer.lock(conversationId);
        access.requireReadable(user, c);
        ChatMessage message = messages.findById(messageId, Audience.STAFF)
                .filter(m -> m.conversationId().equals(c.id()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
        if (!c.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        if (deal == null || deal.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the deal to tag the message with")
                    .localized("refusal.chat.dealRequired");
        }
        DealTag tag = deals.require(c, deal, false, true);
        if (tag.equals(message.deal())) {
            return views.message(message, Audience.STAFF);
        }
        ChatMessage tagged = messages.save(message.tagged(tag, staff));
        c.logMessageAction(ConversationEventType.MESSAGE_TAGGED, staff, tagged.id(), tagged.contextId(), null,
                "{\"deal\":\"" + tag.key() + "\"}", clock.instant());
        conversations.append(c.pullLog());
        broadcaster.message(ChatEvent.MESSAGE_UPDATED, views.message(tagged), writer.customerAccounts(c));
        return views.message(tagged, Audience.STAFF);
    }
}
