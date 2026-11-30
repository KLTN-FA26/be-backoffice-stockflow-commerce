package com.stockflow.chat.internal.repository;

import com.stockflow.chat.internal.domain.ReadScope;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A {@link ReadScope} as SQL over {@code chat.conversation c}, one predicate for every staff list (the queue, the
 * badge, the search, the customer panel), so the lists and {@code ChatAccess.mayRead} cannot drift apart.
 *
 * <p>The customers come in as one {@code uuid[]} parameter ({@code = ANY(CAST(:x AS uuid[]))}), not an IN list: a
 * reader acts for every customer without a working owner, which can be many, and one array is one bind parameter
 * whatever its length. Nothing is joined across schemas: the set was worked out by {@code customer :: api}.</p>
 */
final class ReadScopeSql {

    private ReadScopeSql() {
    }

    /**
     * Appends the scope's condition to {@code where} (nothing for {@link ReadScope#all}) and its parameters, named so
     * that they collide with no other parameter of the chat's queries.
     */
    static void append(StringBuilder where, Map<String, Object> params, ReadScope scope) {
        if (scope.everything()) {
            return;
        }
        where.append(" and (c.customer_id = any(cast(:scopeCustomers as uuid[])) or (c.assigned_agent_id ="
                + " :scopeReader and c.status not in ").append(ConversationRepositoryAdapter.ENDED).append("))");
        params.put("scopeCustomers", array(scope.customerIds()));
        params.put("scopeReader", scope.readerId());
    }

    /** A Postgres array literal of the ids ({@code {a,b}}); {@code {}} for none, which matches nothing. */
    static String array(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }
}
