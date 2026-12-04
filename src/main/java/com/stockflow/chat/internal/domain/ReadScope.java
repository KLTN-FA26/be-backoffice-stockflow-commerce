package com.stockflow.chat.internal.domain;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Which conversations a staff list may show (role screens §C-C, QUYET-DINH A1-A3): those of the customers the reader
 * acts for, plus the open ones assigned to the reader - the predicate of {@code ChatAccess} in the form a query
 * can state, {@code customer_id = ANY(:customers) OR (assigned_agent_id = :reader AND status not ended)}.
 *
 * <p>"Everything" is a value of its own and never the meaning of an empty or missing set: a reader who acts for no
 * customer still sees the open conversations handed to them, and nothing else. A list that forgot its scope would show
 * every customer's conversations to every salesperson, so there is no default - each list states its scope.</p>
 *
 * @param everything  a chat supervisor or a holder of {@code customer-sales-owners:UPDATE}: no restriction
 * @param customerIds the customers the reader acts for (owned, covered today, without a working owner); empty for none
 * @param readerId    the reader, whose open assigned conversations are readable whatever their customer; null only
 *                    when {@code everything}
 */
public record ReadScope(boolean everything, Set<UUID> customerIds, UUID readerId) {

    private static final ReadScope EVERYTHING = new ReadScope(true, Set.of(), null);

    public ReadScope {
        customerIds = customerIds == null ? Set.of() : Set.copyOf(customerIds);
        if (!everything) {
            Objects.requireNonNull(readerId, "A limited scope names its reader");
        }
    }

    /** No restriction: chat supervision, or a manager who acts for every customer. */
    public static ReadScope all() {
        return EVERYTHING;
    }

    /** The customers {@code readerId} acts for, and the open conversations assigned to {@code readerId}. */
    public static ReadScope of(Set<UUID> customerIds, UUID readerId) {
        return new ReadScope(false, customerIds, readerId);
    }
}
