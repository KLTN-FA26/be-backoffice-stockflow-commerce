package com.stockflow.order.api;

import com.stockflow.common.security.CurrentUser;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 4B-8 (kltn-docs 17 BR-28): a chat message offered as the customer's consent to a moved delivery window - whose
 * conversation it is and who sent it, so a window is not recorded as agreed on a message the customer never wrote.
 *
 * <p>The rule, here once and in {@code ordering.check_delivery_batch_of_order} again: a message the order's customer
 * sent, not taken back, in <b>any</b> of the customer's own conversations. Which order a conversation was opened about
 * says nothing: since V20270301000800 a customer has one long-lived general conversation and one per design project,
 * and a message there may be about any of their orders. Sales cite the exact message, and the change shows it.</p>
 *
 * <p>An interface in {@code order :: api} implemented <b>by the chat module</b>, as payment's {@code InstallmentOrders}
 * is by order: {@code chat} already depends on {@code order :: api}, so order calling the chat module would close a
 * cycle {@code ModularityTest} rejects.</p>
 */
public interface ConsentMessages {

    /**
     * @param customerId   the customer whose conversation the message is in
     * @param fromCustomer whether the customer sent it (not Sales, not the system)
     * @param deleted      whether its author took it back (16): words withdrawn are no consent
     */
    record Message(UUID messageId, UUID customerId, boolean fromCustomer, boolean deleted) {

        /** Whether this message is consent of {@code orderCustomerId}, the customer of the order it is cited for. */
        public boolean isConsentOf(UUID orderCustomerId) {
            return fromCustomer && !deleted && orderCustomerId != null && orderCustomerId.equals(customerId);
        }
    }

    Optional<Message> find(UUID messageId);

    /**
     * A message as Sales reads it when choosing the customer's consent, and in the window's history (17 BR-28).
     *
     * @param kind            {@code TEXT}, or {@code ATTACHMENT} (files with an optional caption)
     * @param text            what the customer wrote; null for files without a caption, and for a message taken back
     *                        (deleted: its text is no longer shown to anyone, 16)
     * @param subject         the conversation's subject, when it has one
     */
    record Excerpt(UUID messageId, String kind, String text, String subject, Instant sentAt, boolean deleted) {
    }

    /**
     * The messages the customer sent that {@link #find} would accept as consent for any of their orders - in any of the
     * customer's own conversations ({@link Message#isConsentOf}) - newest first, at most {@code limit}, and only those in a
     * conversation {@code reader} may read on the staff chat screen (role screens QUYET-DINH A1-A5): a chat supervisor
     * every one; whoever may act for the customer today (the owner, the owner's cover in force, anyone while it has no
     * working owner) all of the customer's; the agent an open conversation is assigned to, that one. Anyone else gets
     * none - an empty list, never a refusal: offering the customer's words is a read of their chat, which Sales may not
     * do for every customer, while citing an uploaded file stays open to them (BE-2 review S2-2). A message taken back
     * (deleted) is not offered; neither is a card, a system line or an internal note: only what the customer wrote
     * (text) or attached (files).
     */
    List<Excerpt> customerMessages(UUID customerId, int limit, CurrentUser reader);

    /** The excerpts of the given messages (a deleted one included, without its text), by id; unknown ids are absent. */
    Map<UUID, Excerpt> excerpts(Collection<UUID> messageIds);
}
