package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.chat.internal.domain.SenderType;
import com.stockflow.chat.internal.domain.Visibility;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A message as both REST and the socket show it. The chat's responses are the service's views, not DTOs of the
 * controller layer, because the same shapes are published over STOMP from the service layer; one shape for both is what
 * lets a client merge what it fetched with what it was pushed.
 *
 * @param seq       the message's place in the conversation; the cursor of {@code before} / {@code since}
 * @param body      null for a deleted message, and for a card or a file sent without text
 * @param mentions  the staff a note mentions; empty otherwise (and a customer never sees a note)
 * @param replyTo   the message it quotes (chat by deal); null for none
 * @param deal      the deal or the design topic it belongs to (chat by deal), as the reader may see it; null for none,
 *                  and for the customer when they may not see that deal yet
 */
public record ChatMessageView(UUID id, UUID conversationId, long seq, MessageKind kind, Visibility visibility,
                              SenderType senderType, UUID senderId, String senderName, String body,
                              String clientMessageId, UUID contextId, Card card, List<Attachment> attachments,
                              Set<UUID> mentions, Instant sentAt, Instant editedAt, boolean deleted, ReplyTo replyTo,
                              Deal deal) {

    /**
     * The message quoted, enough to draw the quote above the reply and jump to it.
     *
     * @param excerpt    the start of its text (at most {@link #EXCERPT} characters); null for a card, a file with no
     *                   caption, or a deleted message
     * @param cardKind   for a card, its kind; null otherwise
     * @param cardNumber for a card, its document's number; null otherwise
     */
    public record ReplyTo(UUID id, long seq, MessageKind kind, SenderType senderType, String senderName,
                          String excerpt, CardKind cardKind, String cardNumber, boolean deleted) {

        /** The longest excerpt of a quoted text. */
        public static final int EXCERPT = 120;
    }

    /**
     * A message's deal (or the design topic, {@code design}) as the reader may see it: its key - what the thread is
     * filtered by - and the numbers of its quote and its order that the reader may see, joined in {@code label}.
     */
    public record Deal(String key, boolean design, String label, UUID quoteId, String quoteNumber, UUID orderId,
                       String orderNumber) {
    }

    /**
     * A card: its kind, its state and its data, as the card's kind shapes it (docs/chat-fe-contract.md).
     *
     * @param customerActions what the customer may do on it now ({@code ACCEPT}, {@code REQUEST_CHANGES},
     *                        {@code APPROVE}, {@code REQUEST_REPRINT}, {@code RATE}); empty once it is not open
     * @param staffActions    what Sales may do on it now ({@code CONFIRM_REQUEST}, navigation only)
     */
    public record Card(CardKind kind, CardState state, JsonNode payload, Instant updatedAt,
                       List<String> customerActions, List<String> staffActions) {
    }

    /** A file of the message; its link is asked for separately (a short-lived signed URL). */
    public record Attachment(UUID id, String fileName, String contentType, long sizeBytes, Integer width,
                             Integer height) {
    }
}
