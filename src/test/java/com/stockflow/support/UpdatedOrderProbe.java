package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared check of the owner's default list order (SORT-COL-0303): with no sort asked for, a list returns its rows by
 * {@code coalesce(last_modified_at, created_at) DESC, id DESC}; a sort the client asks for wins.
 *
 * <p>A test creates five rows of the list through its usual fixture and hands their ids, newest-created first or in any
 * order, to {@link #arrange}. The five get stamps in the year 2090, so they sit above everything else other tests left in
 * the shared database, and the stamps are chosen so that no wrong order can look right:</p>
 * <ul>
 *   <li>{@code a}: modified last, created long ago - a list by creation puts it fourth;</li>
 *   <li>{@code b}: never modified ({@code last_modified_at} NULL), created second to last - a list by the bare column
 *       puts it first or last, never second;</li>
 *   <li>{@code c}: modified before {@code b} was created, created first of all;</li>
 *   <li>{@code d} and {@code e}: the same stamp, so only {@code id DESC} decides between them.</li>
 * </ul>
 */
public final class UpdatedOrderProbe {

    private static final Instant BASE = Instant.parse("2090-01-01T00:00:00Z");

    /** The five rows, in the order the default must list them. */
    public record Five(UUID a, UUID b, UUID c, UUID d, UUID e, Runnable restorer) {

        /**
         * Puts the five rows' stamps back as they were. A test calls it last: stamps in 2090 left in the shared database
         * would sit above every row another test makes in the same list.
         */
        public void restore() {
            restorer.run();
        }

        /** What a list with no sort must return, topmost first. */
        public List<UUID> defaultOrder() {
            return List.of(a, b, c, higher(d, e), lower(d, e));
        }

        /** What {@code lastModifiedAt,asc} must return among the five. */
        public List<UUID> ascending() {
            return List.of(lower(d, e), higher(d, e), c, b, a);
        }

        public List<UUID> all() {
            return List.of(a, b, c, d, e);
        }

        /** The five by id, as PostgreSQL orders ids - what a sort on a column all five share leaves, by the tie-break. */
        public List<UUID> byId(boolean ascending) {
            List<UUID> sorted = new ArrayList<>(all());
            sorted.sort(ascending ? asDatabase() : asDatabase().reversed());
            return sorted;
        }
    }

    private UpdatedOrderProbe() {
    }

    /** Stamps {@code ids} (five, any order) in {@code table} (schema-qualified) and names them a to e. */
    public static Five arrange(JdbcTemplate jdbc, TransactionTemplate tx, String table, List<UUID> ids) {
        return arrange(jdbc, tx, table, "created_at", null, ids);
    }

    /**
     * The same for a table whose "created" column has another name ({@code createdColumn}: a delay alert has only
     * {@code opened_at}) and whose trigger {@code trigger} - null for none - refuses a change to it: the trigger is off for
     * the stamping and for putting the stamps back, in the transaction that does it.
     */
    public static Five arrange(JdbcTemplate jdbc, TransactionTemplate tx, String table, String createdColumn,
                               String trigger, List<UUID> ids) {
        assertThat(ids).hasSize(5).doesNotHaveDuplicates();
        List<Object[]> before = ids.stream().map(id -> jdbc.queryForObject(
                "SELECT " + createdColumn + ", last_modified_at FROM " + table + " WHERE id = ?",
                (rs, n) -> new Object[]{rs.getTimestamp(1), rs.getTimestamp(2)}, id)).toList();
        Runnable restorer = () -> tx.executeWithoutResult(s -> {
            triggerOff(jdbc, table, trigger);
            for (int i = 0; i < ids.size(); i++) {
                jdbc.update("UPDATE " + table + " SET " + createdColumn + " = ?, last_modified_at = ? WHERE id = ?",
                        before.get(i)[0], before.get(i)[1], ids.get(i));
            }
            triggerOn(jdbc, table, trigger);
        });
        Five five = new Five(ids.get(0), ids.get(1), ids.get(2), ids.get(3), ids.get(4), restorer);
        tx.executeWithoutResult(s -> {
            triggerOff(jdbc, table, trigger);
            stamp(jdbc, table, createdColumn, five.a, 1, 9);
            stamp(jdbc, table, createdColumn, five.b, 8, null);
            stamp(jdbc, table, createdColumn, five.c, 0, 7);
            stamp(jdbc, table, createdColumn, five.d, 2, 6);
            stamp(jdbc, table, createdColumn, five.e, 3, 6);
            triggerOn(jdbc, table, trigger);
        });
        return five;
    }

    private static void triggerOff(JdbcTemplate jdbc, String table, String trigger) {
        if (trigger != null) {
            jdbc.execute("ALTER TABLE " + table + " DISABLE TRIGGER " + trigger);
        }
    }

    private static void triggerOn(JdbcTemplate jdbc, String table, String trigger) {
        if (trigger != null) {
            jdbc.execute("ALTER TABLE " + table + " ENABLE TRIGGER " + trigger);
        }
    }

    /** {@code created} and {@code modified} are days after the base; a null {@code modified} is a NULL column. */
    private static void stamp(JdbcTemplate jdbc, String table, String createdColumn, UUID id, int created,
                              Integer modified) {
        int changed = jdbc.update("UPDATE " + table + " SET " + createdColumn + " = ?, last_modified_at = ? WHERE id = ?",
                Timestamp.from(BASE.plus(Duration.ofDays(created))),
                modified == null ? null : Timestamp.from(BASE.plus(Duration.ofDays(modified))), id);
        assertThat(changed).as("a row of %s with id %s", table, id).isEqualTo(1);
    }

    /** The five, in the order {@code listed} has them (other rows left out); fails if one is missing. */
    public static List<UUID> among(Five five, List<UUID> listed) {
        List<UUID> found = new ArrayList<>(listed.stream().filter(five.all()::contains).toList());
        assertThat(found).as("the list returned all five rows").containsExactlyInAnyOrderElementsOf(five.all());
        return found;
    }

    /** The default: the five come first, in {@link Five#defaultOrder()}. */
    public static void assertDefault(Five five, List<UUID> listed) {
        assertThat(listed.size()).isGreaterThanOrEqualTo(5);
        assertThat(listed.subList(0, 5))
                .as("no sort asked: coalesce(last_modified_at, created_at) DESC, id DESC").isEqualTo(five.defaultOrder());
    }

    /** {@code lastModifiedAt,asc}: the same expression the other way, ties by id the same way. */
    public static void assertAscending(Five five, List<UUID> listed) {
        assertThat(among(five, listed)).as("lastModifiedAt,asc").isEqualTo(five.ascending());
    }

    /** A sort asked for on a column the five share: they come in id order, in the direction asked (the tie-break). */
    public static void assertSortedByIdWhenKeyIsShared(Five five, List<UUID> listed, boolean ascending) {
        assertThat(among(five, listed)).as("an explicit sort replaces the default; ties by id").isEqualTo(five.byId(ascending));
    }

    private static UUID higher(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) > 0 ? x : y;
    }

    private static UUID lower(UUID x, UUID y) {
        return higher(x, y).equals(x) ? y : x;
    }

    /** Orders UUIDs the way PostgreSQL does (by bytes, which is the canonical text order). */
    public static Comparator<UUID> asDatabase() {
        return Comparator.comparing(UUID::toString);
    }
}
