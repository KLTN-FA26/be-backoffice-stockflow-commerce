package com.stockflow.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.DataSourceUnwrapper;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqlLog#during} records the statements of the thread that called it and of no other. The application under test
 * keeps working while a test measures a call - scheduled jobs, after-commit listeners - and a write one of them ran
 * meanwhile was once reported as the call's ({@code CartonPrintSetIntegrationTest}'s read-only scan, CI on develop
 * 2026-12-15). Here another thread writes through Hibernate and JdbcTemplate inside the capture, on purpose.
 *
 * <p>It also pins why the capture no longer reads the SQL loggers: with logging switched off underneath it - what a
 * context re-initialising Logback did to the old capture, which then recorded nothing (CI on develop, 2026-12-17 and
 * 2026-12-18) - every statement is still recorded, and an empty capture fails instead of passing as "ran nothing".</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
// The properties of the *ListsDefaultOrderIntegrationTest classes, so this class starts no context of its own.
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class SqlLogIntegrationTest {

    /** A write that changes nothing: no lock has this name. */
    private static final String WRITE = "UPDATE platform.shedlock SET locked_by = locked_by WHERE name = ";

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired DataSource dataSource;

    @Test
    @DisplayName("what another thread writes during the capture - a scheduled job's work - is not the call's: only the "
            + "calling thread's statements are recorded, JdbcTemplate's and Hibernate's alike")
    void anotherThreadsStatementsAreNotRecorded() {
        ExecutorService job = Executors.newSingleThreadExecutor();
        try {
            List<String> statements = SqlLog.during(() -> {
                jdbc.queryForObject("SELECT ?::int AS mine", Integer.class, 1);
                try {
                    // Started and finished inside the capture, so nothing but the thread keeps it out.
                    job.submit(() -> {
                        jdbc.update(WRITE + "?", "sql-log-no-such-lock");
                        tx.executeWithoutResult(status -> entityManager
                                .createNativeQuery(WRITE + "'sql-log-no-such-lock'").executeUpdate());
                    }).get(30, TimeUnit.SECONDS);
                } catch (Exception failed) {
                    throw new AssertionError(failed);
                }
                tx.executeWithoutResult(status -> entityManager.createNativeQuery("SELECT 2 AS mine_too")
                        .getSingleResult());
            });

            assertThat(statements).containsExactly("select ?::int as mine", "select 2 as mine_too");
        } finally {
            job.shutdownNow();
        }
    }

    @Test
    @DisplayName("Hibernate's statements and JdbcTemplate's, with arguments or without, and plain JDBC: each recorded "
            + "once, as written, lower-cased with spaces collapsed")
    void everyWayToTheDatabaseIsRecorded() {
        List<String> statements = SqlLog.during(() -> {
            jdbc.queryForObject("SELECT   ?::int AS prepared", Integer.class, 1);
            jdbc.queryForObject("SELECT 2 AS\n  plain", Integer.class);
            tx.executeWithoutResult(status -> entityManager.createNativeQuery("SELECT 3 AS hibernate")
                    .getSingleResult());
            try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
                sql.executeQuery("SELECT 4 AS by_hand").close();
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });

        assertThat(statements).containsExactly("select ?::int as prepared", "select 2 as plain", "select 3 as hibernate",
                "select 4 as by_hand");
    }

    @Test
    @DisplayName("a capture inside a capture: the inner one has its own statements, the outer one all of them")
    void nestedCaptures() {
        List<List<String>> inner = new java.util.ArrayList<>();
        List<String> outer = SqlLog.during(() -> {
            jdbc.queryForObject("SELECT 1 AS before_inner", Integer.class);
            inner.add(SqlLog.during(() -> jdbc.queryForObject("SELECT 2 AS inside", Integer.class)));
            jdbc.queryForObject("SELECT 3 AS after_inner", Integer.class);
        });

        assertThat(inner.get(0)).containsExactly("select 2 as inside");
        assertThat(outer).containsExactly("select 1 as before_inner", "select 2 as inside", "select 3 as after_inner");
    }

    @Test
    @DisplayName("the regression: while another thread keeps switching the SQL loggers off and logging is suppressed "
            + "outright (as Boot does while it re-initialises Logback for a context starting), the capture still "
            + "records every statement")
    void loggingChangedMeanwhileDoesNotEmptyTheCapture() throws Exception {
        LoggerContext logging = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger hibernateSql = logging.getLogger("org.hibernate.SQL");
        Logger jdbcTemplate = logging.getLogger("org.springframework.jdbc.core.JdbcTemplate");
        Level hibernateLevel = hibernateSql.getLevel();
        Level jdbcTemplateLevel = jdbcTemplate.getLevel();
        TurboFilter suppressAll = new TurboFilter() {
            @Override
            public FilterReply decide(org.slf4j.Marker marker, Logger logger, Level level, String format,
                    Object[] params, Throwable t) {
                return FilterReply.DENY;
            }
        };
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService meddler = Executors.newSingleThreadExecutor();
        try {
            Future<?> meddling = meddler.submit(() -> {
                while (running.get()) {
                    hibernateSql.setLevel(Level.OFF);
                    jdbcTemplate.setLevel(Level.OFF);
                    hibernateSql.detachAndStopAllAppenders();
                    jdbcTemplate.detachAndStopAllAppenders();
                    Thread.onSpinWait();
                }
            });
            logging.addTurboFilter(suppressAll);
            for (int round = 0; round < 20; round++) {
                List<String> statements = SqlLog.during(() -> {
                    jdbc.queryForObject("SELECT ?::int AS while_logging_is_off", Integer.class, 1);
                    tx.executeWithoutResult(status -> entityManager
                            .createNativeQuery("SELECT 2 AS hibernate_while_logging_is_off").getSingleResult());
                });
                assertThat(statements).as("round %d", round).containsExactly("select ?::int as while_logging_is_off",
                        "select 2 as hibernate_while_logging_is_off");
            }
            running.set(false);
            meddling.get(30, TimeUnit.SECONDS);
        } finally {
            running.set(false);
            meddler.shutdownNow();
            logging.getTurboFilterList().remove(suppressAll);
            hibernateSql.setLevel(hibernateLevel);
            jdbcTemplate.setLevel(jdbcTemplateLevel);
        }
    }

    @Test
    @DisplayName("a call that gives the database nothing on this thread is a failure that says so, never an empty list "
            + "a \"wrote nothing\" assertion would pass on")
    void nothingCapturedFailsPlainly() {
        assertThatThrownBy(() -> SqlLog.during(() -> { }))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("captured NO statement at all");
    }

    @Test
    @DisplayName("the context's data source is the capturing wrapper, and the pool is still found behind it - by unwrap "
            + "and by Boot's DataSourceUnwrapper, which the pool metrics use")
    void thePoolIsReachableThroughTheWrapper() throws Exception {
        assertThat(dataSource).isInstanceOf(SqlCapture.CapturingDataSource.class);
        assertThat(dataSource.isWrapperFor(HikariDataSource.class)).isTrue();
        assertThat(dataSource.unwrap(HikariDataSource.class).getPoolName()).isEqualTo("stockflow-pool");
        assertThat(DataSourceUnwrapper.unwrap(dataSource, HikariConfigMXBean.class, HikariDataSource.class)).isNotNull();
    }
}
