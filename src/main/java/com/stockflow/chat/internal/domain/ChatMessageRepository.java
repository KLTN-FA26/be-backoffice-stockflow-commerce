package com.stockflow.chat.internal.domain;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for {@link ChatMessage}.
 *
 * <p><b>Every read names its {@link Audience}</b> and the adapter filters on it in the query. That is the one place an
 * internal note is kept from a customer (16 BR-07): a controller or a socket handler cannot forget a filter it never
 * applies.</p>
 */
public interface ChatMessageRepository {

    /** Inserts a new message with its files and mentions, or stores what may change of an existing one. */
    ChatMessage save(ChatMessage message);

    Optional<ChatMessage> findById(UUID id, Audience audience);

    /** The message a file belongs to, when {@code audience} may see it. */
    Optional<ChatMessage> findByAttachment(UUID attachmentId, Audience audience);

    /**
     * The message a client sent under {@code clientMessageId} in the conversation, whoever sent it and whatever its
     * visibility: only for the retry check, which compares the sender before saying anything about it.
     */
    Optional<ChatMessage> findByClientMessageId(UUID conversationId, String clientMessageId);

    /** Up to {@code limit} messages before {@code beforeSeq} (all, when null), the newest first. */
    List<ChatMessage> before(UUID conversationId, Audience audience, Long beforeSeq, int limit);

    /** Up to {@code limit} messages after {@code afterSeq}, the oldest first: what a client missed while offline. */
    List<ChatMessage> after(UUID conversationId, Audience audience, long afterSeq, int limit);

    /** The last message of each conversation that {@code audience} sees. */
    Map<UUID, ChatMessage> lastOf(Collection<UUID> conversationIds, Audience audience);

    /** How many messages of each conversation {@code readerId} has not read: seen by them, sent by someone else. */
    Map<UUID, Long> unread(Collection<UUID> conversationIds, UUID readerId, Audience audience);

    /**
     * Per conversation, its newest card still OPEN - the one thing it waits on now, a quote to accept, a contract to
     * sign - but a rating survey, which waits on nobody's work (design §7.0: the list's {@code latestStatus}). One
     * statement for a whole page; a conversation with none is left out.
     */
    Map<UUID, ChatMessage> latestOpenCardOf(Collection<UUID> conversationIds);

    /** Where a card is: its conversation, its message and its place in it. */
    record CardLocation(UUID conversationId, UUID messageId, long seq) {
    }

    /**
     * Per document id, the newest card of {@code kind} in {@code customerId}'s conversations whose payload names it in
     * {@code field} - not a copy a merge moved elsewhere (SUPERSEDED, D7): the project dossier's "jump to the card"
     * (design §7.4). One statement for all of them.
     */
    Map<UUID, CardLocation> cardsNaming(UUID customerId, CardKind kind, String field, Collection<UUID> documentIds);

    /**
     * The badge of a reader: in how many conversations, and how many messages, they have not read. For a customer
     * ({@code customerId} set), their conversations; for the staff ({@code assignedTo} set), those in their charge that
     * they may still read ({@code scope}): an ended conversation of a customer who moved to another salesperson stays
     * assigned to the old one, who no longer reads it and must not be told it has news.
     */
    UnreadTotal unreadTotal(UUID readerId, Audience audience, UUID customerId, UUID assignedTo, ReadScope scope);

    /** A badge: conversations with something unread, and the messages unread in them. */
    record UnreadTotal(long conversations, long messages) {
    }

    /** The cards of {@code kind} about a document, in any conversation, the newest first. */
    List<ChatMessage> cardsAbout(ContextRef about, CardKind kind);

    /** The cards of {@code kinds} in one of {@code states}, in the customer's conversations, the newest first. */
    List<ChatMessage> cardsOf(UUID customerId, Collection<CardKind> kinds, Collection<CardState> states);

    /**
     * Serialises posting or updating the card of {@code kind} about one document until this transaction ends
     * (CHAT-HOP-DONG D11, the review of 2026-12-03): a transaction-scoped advisory lock
     * {@code chat-card:<kind>:<documentId>}, taken before the card is looked up, so two events about the same document
     * at once - two listeners, each in its own transaction - post one card, and open at most one conversation for it.
     * Taken before any conversation row lock ({@code chat/package-info.java}).
     */
    void lockCard(CardKind kind, UUID documentId);

    /** The cards of {@code kind} still OPEN in one conversation. */
    List<ChatMessage> openCardsIn(UUID conversationId, CardKind kind);

    /**
     * Messages whose text matches {@code query} (16 package 3 search for the staff: full-text, accents ignored, and
     * a plain substring for a word typed in part), deleted ones never, the newest first.
     *
     * @param customerId     only this customer's conversations; null for every customer
     * @param conversationId only this conversation; null for any
     * @param scope          only the conversations the reader may read (role screens §C-C)
     */
    Slice<ChatMessage> search(String query, Audience audience, UUID customerId, UUID conversationId, ReadScope scope,
                              int page, int size);
}
