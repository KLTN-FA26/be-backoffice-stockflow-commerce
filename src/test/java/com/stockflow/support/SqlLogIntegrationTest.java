package com.stockflow.support;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqlLog#during} records the statements of the thread that called it and of no other. The application under test
 * keeps working while a test measures a call - scheduled jobs, after-commit listeners - and a write one of them ran
 * meanwhile was once reported as the call's ({@code CartonPrintSetIntegrationTest}'s read-only scan, CI on develop
 * 2026-12-15). Here another thread writes through both loggers the class listens to, inside the capture, on purpose.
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
}
