package com.stockflow.common.lock;

import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The scheduler's lock provider, telling a job that must not be skipped quietly ({@link SchedulerLockFallback}) when
 * its lock was lost to the store rather than to another instance (review R2-3).
 *
 * <p>ShedLock answers "not locked" for two different things. Another instance holds the lock: the job runs there, and
 * skipping it here is right. Or the store failed: a connection that cannot be had is thrown out of the job, and a few
 * SQL failures - a bad statement, an uncategorised SQL error, a transaction system error - are logged by ShedLock and
 * answered as "not locked", which looks exactly like the first case. For a job with a fallback this asks the store,
 * when the lock was not taken, whether a live holder exists ({@code lock_until} in the future, by the database's
 * clock as ShedLock writes it); when none does, or the store cannot even say, the job's fallback runs before the job
 * is skipped. A thrown failure runs the fallback and is thrown on, so the scheduler still logs it.</p>
 *
 * <p>Jobs without a fallback go straight to the delegate: nothing changes for them. A job whose own run releases its
 * lock at once could be seen with no holder by a second instance a moment later and fall back for nothing; a job with
 * a fallback therefore keeps its lock a little ({@code lockAtLeastFor}).</p>
 */
public final class FallbackLockProvider implements LockProvider {

    private static final Logger log = LoggerFactory.getLogger(FallbackLockProvider.class);

    private final LockProvider delegate;
    private final Supplier<List<SchedulerLockFallback>> fallbacks;
    private final Predicate<String> heldByAnyone;

    /**
     * @param delegate     the store's provider
     * @param fallbacks    the jobs' fallbacks, read when a lock is asked (beans are built after this one)
     * @param heldByAnyone whether a live holder of the named lock exists; may throw when the store is down
     */
    public FallbackLockProvider(LockProvider delegate, Supplier<List<SchedulerLockFallback>> fallbacks,
                                Predicate<String> heldByAnyone) {
        this.delegate = delegate;
        this.fallbacks = fallbacks;
        this.heldByAnyone = heldByAnyone;
    }

    @Override
    public Optional<SimpleLock> lock(LockConfiguration configuration) {
        String name = configuration.getName();
        List<SchedulerLockFallback> mine = fallbacks.get().stream().filter(f -> name.equals(f.lockName())).toList();
        if (mine.isEmpty()) {
            return delegate.lock(configuration);
        }
        Optional<SimpleLock> lock;
        try {
            lock = delegate.lock(configuration);
        } catch (RuntimeException failed) {
            fallBack(name, mine, failed);
            throw failed;
        }
        if (lock.isPresent()) {
            return lock;
        }
        boolean held;
        try {
            held = heldByAnyone.test(name);
        } catch (RuntimeException failed) {
            fallBack(name, mine, failed);
            return lock;
        }
        if (!held) {
            fallBack(name, mine, null);
        }
        return lock;
    }

    private static void fallBack(String name, List<SchedulerLockFallback> fallbacks, RuntimeException cause) {
        log.warn("Scheduler lock {} could not be taken and no instance holds it: the lock store failed ({}); "
                + "running the job's fallback", name, cause == null ? "answered not locked" : cause.toString());
        for (SchedulerLockFallback fallback : fallbacks) {
            try {
                fallback.lockUnavailable(cause);
            } catch (RuntimeException failed) {
                log.error("The fallback of scheduler lock {} failed", name, failed);
                if (cause != null) {
                    cause.addSuppressed(failed);
                }
            }
        }
    }
}
