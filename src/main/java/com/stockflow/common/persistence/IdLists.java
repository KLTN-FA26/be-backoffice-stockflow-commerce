package com.stockflow.common.persistence;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * An id list of any length, made safe for one SQL statement. PostgreSQL's JDBC driver refuses a statement with more
 * than 65,535 bind parameters (the wire protocol counts them in an unsigned 16-bit field), and {@code IN (:ids)} - JPQL or SQL alike - binds one parameter per id: a read over a
 * list nothing bounds (every order in progress, every hold of them) fails outright past it, instead of getting slower
 * (review N-4). Two ways out:
 *
 * <ul>
 *   <li>a native query binds the whole list as <b>one</b> array parameter, {@code = ANY(CAST(:ids AS uuid[]))} with
 *       {@link #uuidArray}: one statement whatever the length;</li>
 *   <li>a JPQL query, which cannot take an array, asks in {@link #chunks} of {@value #CHUNK} and joins the answers: one
 *       statement more per thousand ids.</li>
 * </ul>
 */
public final class IdLists {

    /** Ids per statement for a chunked read: far under the driver's limit, few statements for the lists read here. */
    public static final int CHUNK = 1_000;

    private IdLists() {
    }

    /** {@code ids} in pieces of at most {@value #CHUNK}, in their order; none for no id. */
    public static <T> List<List<T>> chunks(Collection<T> ids) {
        return chunks(ids, CHUNK);
    }

    static <T> List<List<T>> chunks(Collection<T> ids, int size) {
        if (size < 1) {
            throw new IllegalArgumentException("A chunk holds at least one id");
        }
        List<T> all = List.copyOf(ids);
        List<List<T>> pieces = new ArrayList<>((all.size() + size - 1) / size);
        for (int from = 0; from < all.size(); from += size) {
            pieces.add(all.subList(from, Math.min(from + size, all.size())));
        }
        return pieces;
    }

    /**
     * The ids as a PostgreSQL array literal, {@code {id1,id2}}, for one parameter cast to {@code uuid[]}. Only
     * {@link UUID#toString()} goes into it, so nothing a user typed is ever spliced into SQL.
     */
    public static String uuidArray(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }
}
