package com.stockflow.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL a call runs, read from the logs Hibernate and {@code JdbcTemplate} write at DEBUG - so a test can say which
 * {@code ORDER BY} a list endpoint really sends to the database, whatever builds it: a Spring Data {@code Sort}, a JPQL
 * string, or hand-written SQL. The levels are raised for the duration of the call only, in the test's own JVM; no property
 * and no extra Spring context is needed.
 *
 * <p><b>The calling thread's statements only.</b> The loggers are the whole JVM's, so while they are raised every thread's
 * SQL passes through them: the scheduled jobs and the after-commit listeners of the application under test run on their
 * own threads at moments no test chooses. Kept, they made a call look as if it had run them - a read-only scan was
 * reported as writing {@code notification.user_notification} and {@code warehouse.putaway_trip_item}, which a reminder
 * job and the putaway hold sweeper had written meanwhile (CI on develop, 2026-12-15). Logback calls an appender on the
 * thread that logs, so the appender keeps an event only when that thread is the one that called {@link #during}: a
 * service call or a MockMvc request runs there. A call that hands its work to another thread is not measured by this
 * class ({@link ThreadStatements} makes the same choice for the same reason).</p>
 *
 * <p>This is the check that says <i>every</i> list endpoint with the owner's default order (SORT-COL-0303) does what it
 * says - without a fixture per list. The behaviour of the order itself (a never-modified row by its creation, a tie by id,
 * a sort asked for winning) is checked on lists with real rows, through {@link UpdatedOrderProbe}.</p>
 */
public final class SqlLog {

    private static final String[] LOGGERS = {"org.hibernate.SQL", "org.springframework.jdbc.core.JdbcTemplate"};
    private static final Pattern STATEMENT = Pattern.compile("\\[(.*)]\\s*$", Pattern.DOTALL);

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
     * Every statement {@code call} ran on the calling thread through Hibernate or a {@code JdbcTemplate}, lower-cased,
     * spaces collapsed; what other threads ran meanwhile is not the call's and is left out (see the class).
     */
    public static List<String> during(Runnable call) {
        List<Logger> loggers = new ArrayList<>();
        List<Level> levels = new ArrayList<>();
        Thread caller = Thread.currentThread();
        ListAppender<ILoggingEvent> appender = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (Thread.currentThread() == caller) {
                    super.append(event);
                }
            }
        };
        appender.start();
        for (String name : LOGGERS) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            loggers.add(logger);
            levels.add(logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(appender);
        }
        try {
            call.run();
        } finally {
            for (int i = 0; i < loggers.size(); i++) {
                loggers.get(i).detachAppender(appender);
                loggers.get(i).setLevel(levels.get(i));
            }
            appender.stop();
        }
        List<String> statements = new ArrayList<>();
        for (ILoggingEvent event : appender.list) {
            String text = event.getFormattedMessage();
            if (event.getLoggerName().endsWith("JdbcTemplate")) {
                // "Executing prepared SQL statement [select ...]": the other lines of this logger carry no SQL.
                Matcher bracketed = STATEMENT.matcher(text);
                if (!text.startsWith("Executing prepared SQL statement") || !bracketed.find()) {
                    continue;
                }
                text = bracketed.group(1);
            }
            statements.add(normalise(text));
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
        assertThat(found).as("an ordered SELECT over %s among: %s", table, statements).isNotNull();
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
