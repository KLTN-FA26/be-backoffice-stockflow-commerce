package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * What the socket carries: one envelope for every event, so a client switches on {@link #type} alone.
 *
 * @param type           {@code message.created}, {@code message.updated}, {@code message.read}, {@code typing},
 *                       {@code conversation.updated}, {@code presence}
 * @param conversationId the conversation it is about; null for presence
 * @param data           the event's body: a {@link ChatMessageView}, a {@link ChatReadMarkerView}, a
 *                       {@link ChatConversationView}, a {@link Typing} or a {@link Presence}; written as
 *                       {@code "data": null} on the staff queue topic, which says only that a conversation changed
 *                       ({@link #changed}) - kept in the JSON although the application leaves nulls out, so a client
 *                       reads "nothing to show, fetch it" rather than a field it does not know
 */
public record ChatEvent(String type, UUID conversationId, @JsonInclude(JsonInclude.Include.ALWAYS) Object data,
                        Instant at) {

    /**
     * The staff queue's event: conversation {@code conversationId} changed, and nothing about it - every staff member
     * may follow the queue, and not every one may read every conversation (role screens §C-C). A client fetches what
     * it may read.
     */
    public static ChatEvent changed(UUID conversationId, Instant at) {
        return new ChatEvent(CONVERSATION_UPDATED, conversationId, null, at);
    }

    public static final String MESSAGE_CREATED = "message.created";
    public static final String MESSAGE_UPDATED = "message.updated";
    public static final String MESSAGE_READ = "message.read";
    public static final String TYPING = "typing";
    public static final String CONVERSATION_UPDATED = "conversation.updated";
    public static final String PRESENCE = "presence";
    /** An internal question asked, answered or withdrawn (CHAT-HOP-DONG §3.3): to the asker and the person asked. */
    public static final String INTERNAL_REQUEST_UPDATED = "internal-request.updated";

    /** Someone is typing (or stopped). Ephemeral: never stored. */
    public record Typing(UUID userId, String side, boolean typing) {
    }

    /** An agent came online or went away. */
    public record Presence(UUID userId, boolean online) {
    }
}
