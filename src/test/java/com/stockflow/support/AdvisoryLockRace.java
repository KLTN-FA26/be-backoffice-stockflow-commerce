package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Races transactions on one transaction-level advisory lock, in an order the test decides: a connection of its own
 * holds the lock {@code key}; each task is started in its own thread and waited for until it queues on that lock (or
 * ends first); then the lock is let go, so the tasks take it in the order they were started, and each runs on from
 * there against whatever the earlier ones did. What a lock-order test needs: two paths that would deadlock if one took
 * its locks the other way round are made to meet exactly there, instead of by luck.
 */
public final class AdvisoryLockRace {

    private static final String WAITING = """
            SELECT count(*) FROM pg_locks
             WHERE locktype = 'advisory' AND NOT granted
               AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)""";

    private AdvisoryLockRace() {
    }

    /** A task's outcome: null when it ended normally, else what it threw. */
    public static List<Throwable> run(DataSource dataSource, JdbcTemplate jdbc, String key, List<Runnable> tasks)
            throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(tasks.size());
        List<Future<?>> running = new ArrayList<>();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                lock.setString(1, key);
                lock.execute();
            }
            for (int i = 0; i < tasks.size(); i++) {
                running.add(threads.submit(tasks.get(i)));
                long queued = i + 1L;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (jdbc.queryForObject(WAITING, Long.class, key) < queued
                        && running.stream().filter(Future::isDone).count() + jdbc.queryForObject(WAITING, Long.class, key)
                        < queued) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("Task " + i + " neither queued on " + key + " nor ended");
                    }
                    Thread.sleep(20);
                }
            }
            holder.commit();
        }
        List<Throwable> outcomes = new ArrayList<>();
        for (Future<?> task : running) {
            try {
                task.get(90, TimeUnit.SECONDS);
                outcomes.add(null);
            } catch (java.util.concurrent.ExecutionException failed) {
                outcomes.add(failed.getCause());
            }
        }
        threads.shutdownNow();
        return outcomes;
    }
}
