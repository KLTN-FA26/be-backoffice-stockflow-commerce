package com.stockflow.common.lock;

/**
 * What a scheduled job does instead when its run was lost to the lock store, not to another instance (review R2-3).
 *
 * <p>Most jobs may be skipped: they run at their next tick. A job that narrows access may not - skipping it leaves open
 * what it was meant to close until the next tick, a day later. Such a job declares a bean of this type for its lock;
 * {@link FallbackLockProvider} calls it when the lock could not be taken and no other instance holds it. A job held by
 * another instance is skipped here as before: it runs there.</p>
 */
public interface SchedulerLockFallback {

    /** The {@code @SchedulerLock} name of the job this stands in for. */
    String lockName();

    /**
     * The job's lock could not be taken and nobody holds it: the lock store failed. Called on the scheduler's thread,
     * before the job is skipped (or its failure thrown). Must not need the database: the store that failed is it.
     *
     * @param cause what the store threw; null when it answered "not locked" without throwing
     */
    void lockUnavailable(RuntimeException cause);
}
