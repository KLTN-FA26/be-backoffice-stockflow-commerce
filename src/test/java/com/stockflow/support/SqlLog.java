package com.stockflow.support;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL a call runs, as the calling thread handed it to JDBC - so a test can say which {@code ORDER BY} a list
 * endpoint really sends to the database, whatever builds it: a Spring Data {@code Sort}, a JPQL string, or hand-written
 * SQL through Hibernate or a {@code JdbcTemplate}. No property and no extra Spring context is needed: the data source of
 * every context that imports {@link PostgresContainer} reports its statements ({@link SqlCapture}).
 *
 * <p><b>Why not the SQL loggers any more.</b> This class used to raise {@code org.hibernate.SQL} and
 * {@code JdbcTemplate} to DEBUG for the call and read an appender. Logback's levels and appenders are one mutable
 * object for the whole JVM, which Spring Boot resets whenever an application context initialises logging again after
 * another one closed (the context cache closes contexts as it evicts them); a capture that overlapped such a change
 * recorded nothing although the SQL ran, and failed at random on CI (develop, 2026-12-17 and 2026-12-18). Worse, a
 * test asserting that a call wrote nothing would have passed on the empty capture. The recorder is now a thread local
 * opened only by {@link #during}: no log level, no other test and no other thread decides what it sees.</p>
 *
 * <p><b>The calling thread's statements only.</b> The scheduled jobs and the after-commit listeners of the application
 * under test run on their own threads at moments no test chooses; counted, they made a call look as if it had run
 * them - a read-only scan was reported as writing {@code notification.user_notification} and
 * {@code warehouse.putaway_trip_item}, which a reminder job and the putaway hold sweeper had written meanwhile (CI on
 * develop, 2026-12-15). A service call or a MockMvc request runs on the test's thread; a call that hands its work to
 * another thread is not measured by this class ({@link ThreadStatements} makes the same choice for the same reason).</p>
 *
 * <p><b>Nothing captured is a failure, never an answer.</b> Every use measures a call that queries, so an empty capture
 * means the capture is not in place (a context without {@link PostgresContainer}) or the call's work left the thread -
 * either way the test would assert on nothing, and {@link #during} says so instead of returning an empty list.</p>
 *
 * <p>This is the check that says <i>every</i> list endpoint with the owner's default order (SORT-COL-0303) does what it
 * says - without a fixture per list. The behaviour of the order itself (a never-modified row by its creation, a tie by id,
 * a sort asked for winning) is checked on lists with real rows, through {@link UpdatedOrderProbe}.</p>
 */
public final class SqlLog {

    /** {@code coalesce(last_modified_at, created_at) DESC, id DESC}, with any table alias. */
    public static final Pattern UPDATED_DESC = Pattern.compile(
            "coalesce\\((\\w+\\.)?last_modified_at, ?(\\w+\\.)?created_at\\) desc, ?(\\w+\\.)?id desc");

    /** The same, oldest first - what a client's {@code lastModifiedAt,asc} means. */
    public static final Pattern UPDATED_ASC = Pattern.compile(
            "coalesce\\((\\w+\\.)?last_modified_at, ?(\\w+\\.)?created_at\\)( asc)?, ?(\\w+\\.)?id( asc)?");

    /** {@code created_at DESC, id DESC}: the order of a table that has no {@code last_modified_at}. */
    public static final Pattern CREATED_DESC = Pattern.compile("(\\w+\\.)?created_at desc, ?(\\w+\\.)?id desc");

    private SqlLog() {
    }

    /**
     * Every statement {@code call} ran on the calling thread - through Hibernate, a {@code JdbcTemplate} or plain JDBC -
     * lower-cased, spaces collapsed, in order; what other threads ran meanwhile is not the call's and is left out (see
     * the class). Fails when nothing at all was captured: see the class for why that is never a result.
     */
    public static List<String> during(Runnable call) {
        if (SqlCapture.wrappedDataSources() == 0) {
            throw new AssertionError("SqlLog sees no SQL in this JVM: no data source was wrapped. The test's context "
                    + "must import PostgresContainer, which installs the capture.");
        }
        List<String> statements = SqlCapture.record(call).stream().map(SqlLog::normalise).toList();
        if (statements.isEmpty()) {
            throw new AssertionError("SqlLog captured NO statement at all for this call. The call ran no SQL on the "
                    + "test's thread, or its context's data source is not wrapped (import PostgresContainer); either way "
                    + "there is nothing to assert on.");
        }
        return statements;
    }

    /**
     * The {@code ORDER BY} clause of the list's own page query: the first SELECT over {@code table} that sorts and does
     * not count (what a list reads around the page - names, counts, sums - is not the list). Anything after the clause
     * (limit, offset, lock) is cut. Hibernate leaves out {@code asc}, the default direction.
     */
    public static String orderByOf(List<String> statements, String table) {
        String found = null;
        for (String sql : statements) {
            if (!sql.startsWith("select") || sql.startsWith("select count(") || !sql.contains(" order by ")
                    || !sql.contains("from " + table + " ")) {
                continue;
            }
            String clause = sql.substring(sql.lastIndexOf(" order by ") + " order by ".length());
            found = clause.replaceAll("\\s+(limit|offset|fetch|for)\\b.*$", "").strip();
            break;
        }
        assertThat(found).as(statements.isEmpty()
                ? "an ordered SELECT over " + table + ", but NO statement was captured at all"
                : "an ordered SELECT over " + table + " among: " + statements).isNotNull();
        return found;
    }

    /** Runs {@code call} and returns the {@code ORDER BY} of its page query over {@code table}. */
    public static String orderBy(String table, Runnable call) {
        return orderByOf(during(call), table);
    }

    /** The list's page query over {@code table} is ordered by {@code pattern} (and by nothing else). */
    public static void assertOrder(String table, Runnable call, Pattern pattern) {
        String orderBy = orderBy(table, call);
        assertThat(orderBy).as("the ORDER BY the list sends").matches(pattern);
    }

    /** Owner decision SORT-COL-0303: touched last first, then the newest id. */
    public static void assertUpdatedFirst(String table, Runnable call) {
        assertOrder(table, call, UPDATED_DESC);
    }

    /** {@code column ASC, id ASC} as written by a client's sort on a column of the table (alias {@code \\w+}). */
    public static Pattern ascendingBy(String column) {
        return Pattern.compile("\\w+\\." + column + "( asc)?, ?\\w+\\.id( asc)?");
    }

    /** {@code column DESC, id DESC}. */
    public static Pattern descendingBy(String column) {
        return Pattern.compile("\\w+\\." + column + " desc, ?\\w+\\.id desc");
    }

    private static String normalise(String sql) {
        return sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
    }
}
