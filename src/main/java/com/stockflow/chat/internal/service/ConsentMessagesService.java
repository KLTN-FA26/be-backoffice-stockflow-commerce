package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.repository.ConsentMessagesAdapter;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.api.ConsentMessages;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The chat module's answer to order about a message offered as a customer's consent (4B-8, kltn-docs 17 BR-28): its
 * conversation's customer and order, whether the customer sent it, and what it says. See {@link ConsentMessages} for
 * why order does not read the chat itself.
 *
 * <p><b>The picker reads the chat, so it asks the chat's read rule.</b> The window-move and address-change pickers
 * hand Sales the customer's own words and the conversations' subjects; which conversations a staff member may read is
 * {@link ChatAccess#mayRead}, the one rule the staff chat screen, the socket and the assistant ask (QUYET-DINH A5: read
 * access is checked on every path the data leaves by). A message of a conversation the caller may not read is left out,
 * so a salesperson who may change the order but does not look after the customer is offered nothing (BE-2 review
 * S2-2). {@link #find} and {@link #excerpts} stay unfiltered: the first only says whether a cited message is the
 * customer's own, the second shows what a change already on record cited.</p>
 */
@Service
public class ConsentMessagesService implements ConsentMessages {

    private final ConsentMessagesAdapter reads;
    private final ConversationRepository conversations;
    private final ChatAccess access;

    public ConsentMessagesService(ConsentMessagesAdapter reads, ConversationRepository conversations,
                                  ChatAccess access) {
        this.reads = reads;
        this.conversations = conversations;
        this.access = access;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Message> find(UUID messageId) {
        return reads.find(messageId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The rule is asked once per conversation the messages are in - a handful for one customer and order - over the
     * conversations as they are now.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public List<Excerpt> customerMessages(UUID customerId, UUID orderId, int limit, CurrentUser reader) {
        if (reader == null || reader.userId() == null) {
            return List.of();
        }
        List<ConsentMessagesAdapter.Offered> offered = reads.customerMessages(customerId, orderId, limit);
        if (offered.isEmpty()) {
            return List.of();
        }
        Map<UUID, Boolean> readable = new HashMap<>();
        for (Conversation c : conversations.findAllById(offered.stream()
                .map(ConsentMessagesAdapter.Offered::conversationId).distinct().toList())) {
            readable.put(c.id(), access.mayRead(reader, c));
        }
        return offered.stream().filter(o -> readable.getOrDefault(o.conversationId(), false))
                .map(ConsentMessagesAdapter.Offered::excerpt).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Excerpt> excerpts(Collection<UUID> messageIds) {
        return reads.excerpts(messageIds);
    }
}
