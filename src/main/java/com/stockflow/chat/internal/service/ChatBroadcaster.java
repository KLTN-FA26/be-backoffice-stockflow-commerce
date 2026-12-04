package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Visibility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Publishes the chat's events to the socket ({@link ChatTopics}), <b>after the transaction commits</b>: a message
 * pushed before its row is committed could be shown and then vanish with a rollback, and a client that fetches the
 * conversation on the push would not find it yet.
 *
 * <p>Sending is best effort. A push that fails is logged and dropped: the message is stored, and a client that missed
 * it catches up with {@code GET .../messages?since=}. Not through Spring Modulith's event registry either, for the same
 * reason: a push retried on the next start would be stale, and every message would leave a row behind.</p>
 *
 * <p>Where a message goes is decided here, once, by its visibility: a customer-visible one to the conversation's topic
 * (and the customer's own queue), a staff-only one to the staff topic alone. Nothing staff-only is ever published where
 * a customer can subscribe (16 BR-07). And nothing of a conversation is published where a staff member who may not
 * read it can subscribe (role screens §C-C): the staff queue topic, which every staff member follows, carries only
 * that a conversation changed ({@link #inbox}); its content goes to the conversation's own topics, whose subscribers
 * were checked, and to the user queues of the people who read it.</p>
 */
@Component
public class ChatBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(ChatBroadcaster.class);

    private final ObjectProvider<SimpMessagingTemplate> template;

    /** The template is looked up when the first event goes out: the broker configuration is built after the services. */
    public ChatBroadcaster(ObjectProvider<SimpMessagingTemplate> template) {
        this.template = template;
    }

    /**
     * A message (created or updated) of a conversation of {@code customerUserId}'s customer: to the topic its
     * visibility allows, and a customer-visible one to the customer's own queue as well.
     *
     * @param customerUserIds the customer's portal account(s) to tell on their own queue; empty for none
     */
    public void message(String type, ChatMessageView message, java.util.Collection<UUID> customerUserIds) {
        ChatEvent event = new ChatEvent(type, message.conversationId(), message, message.sentAt());
        if (message.visibility() == Visibility.STAFF) {
            afterCommit(() -> send(ChatTopics.staff(message.conversationId()), event));
            return;
        }
        afterCommit(() -> {
            send(ChatTopics.conversation(message.conversationId()), event);
            customerUserIds.forEach(user -> sendToUser(user, event));
        });
    }

    /** An event both sides of the conversation see (read markers, typing, the conversation's own changes). */
    public void conversation(UUID conversationId, ChatEvent event) {
        afterCommit(() -> send(ChatTopics.conversation(conversationId), event));
    }

    /**
     * Tells the staff's queue that conversation {@code conversationId} changed - and nothing else: no row, no message,
     * not even its customer ({@link ChatEvent#changed}). Taking an id rather than an event, so no content can be put on
     * the one topic every staff member follows.
     */
    public void inbox(UUID conversationId, java.time.Instant at) {
        ChatEvent event = ChatEvent.changed(conversationId, at);
        afterCommit(() -> send(ChatTopics.INBOX, event));
    }

    /** An event for one person ({@code /user/queue/chat}): only someone who may read what it carries. */
    public void toUser(UUID userId, ChatEvent event) {
        afterCommit(() -> sendToUser(userId, event));
    }

    /**
     * An event for the people {@code recipients} names, worked out <b>after the commit</b>, when the push goes out - not
     * when it is asked for: a person who stopped reading the conversation in a change that committed in between is not
     * sent it. A failure to work them out is logged and the push dropped, like a failed send.
     *
     * @param recipients who may read what the event carries, as things are now; run after the commit, in a transaction
     *                   of its own
     */
    public void toReaders(ChatEvent event, Supplier<? extends Collection<UUID>> recipients) {
        afterCommit(() -> {
            Collection<UUID> readers;
            try {
                readers = recipients.get();
            } catch (RuntimeException failed) {
                log.warn("Chat push {}: its readers could not be worked out; clients catch up over REST",
                        event.type(), failed);
                return;
            }
            readers.forEach(reader -> sendToUser(reader, event));
        });
    }

    public void presence(ChatEvent event) {
        afterCommit(() -> send(ChatTopics.PRESENCE, event));
    }

    private void afterCommit(Runnable push) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    push.run();
                }
            });
        } else {
            push.run();
        }
    }

    private void send(String destination, ChatEvent event) {
        SimpMessagingTemplate messaging = template.getIfAvailable();
        if (messaging == null) {
            return;
        }
        try {
            messaging.convertAndSend(destination, event);
        } catch (RuntimeException failed) {
            log.warn("Chat push {} to {} failed; clients catch up over REST", event.type(), destination, failed);
        }
    }

    private void sendToUser(UUID userId, ChatEvent event) {
        SimpMessagingTemplate messaging = template.getIfAvailable();
        if (messaging == null || userId == null) {
            return;
        }
        try {
            messaging.convertAndSendToUser(userId.toString(), ChatTopics.USER_QUEUE, event);
        } catch (RuntimeException failed) {
            log.warn("Chat push {} to a user queue failed; clients catch up over REST", event.type(), failed);
        }
    }
}
