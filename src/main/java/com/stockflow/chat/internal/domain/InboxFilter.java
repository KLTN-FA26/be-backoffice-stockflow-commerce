package com.stockflow.chat.internal.domain;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What the staff's queue shows (16 §4.1, BR-09). Every condition given must hold.
 *
 * @param statuses   the statuses shown; empty means every status but the ended ones - or every status at all when
 *                   {@code unreadBy} is set, because the badge ({@code GET /chat/unread-count}) counts an unread
 *                   message wherever it is, and the unread view must list exactly what the badge counts
 * @param assignedTo only this agent's conversations; null for anyone's
 * @param unassigned only those nobody has
 * @param overdue    only those whose first answer or resolution is late (BR-09)
 * @param customerId only this customer's; null for every customer's
 * @param about      only those about this document; null for any
 * @param scope      the conversations the reader may read (role screens §C-C); never null - there is no default scope
 * @param unreadBy   only those in which this staff member has an unread message, counted as the badge counts them;
 *                   null for no such condition
 */
public record InboxFilter(Set<ConversationStatus> statuses, UUID assignedTo, boolean unassigned, boolean overdue,
                          UUID customerId, ContextRef about, ReadScope scope, UUID unreadBy) {

    public InboxFilter {
        Objects.requireNonNull(scope, "A staff list states its read scope");
        if (statuses == null || statuses.isEmpty()) {
            Set<ConversationStatus> shown = EnumSet.noneOf(ConversationStatus.class);
            for (ConversationStatus status : ConversationStatus.values()) {
                if (unreadBy != null || !status.isEnded()) {
                    shown.add(status);
                }
            }
            statuses = Set.copyOf(shown);
        } else {
            statuses = Set.copyOf(statuses);
        }
    }
}
