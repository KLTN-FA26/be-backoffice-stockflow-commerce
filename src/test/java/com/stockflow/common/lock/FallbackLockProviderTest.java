package com.stockflow.common.lock;

import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Review R2-3: a job that must not be skipped quietly learns when its lock was lost to the store, and only then - a
 * lock another instance holds is skipped as before, and jobs without a fallback see the store's provider unchanged.
 */
class FallbackLockProviderTest {

    private static final String JOB = "job.with.fallback";

    private final LockProvider store = mock(LockProvider.class);
    private final List<RuntimeException> fellBack = new ArrayList<>();
    private final SchedulerLockFallback fallback = new SchedulerLockFallback() {
        @Override
        public String lockName() {
            return JOB;
        }

        @Override
        public void lockUnavailable(RuntimeException cause) {
            fellBack.add(cause == null ? new IllegalStateException("answered not locked") : cause);
        }
    };

    private FallbackLockProvider provider(Predicate<String> heldByAnyone) {
        return new FallbackLockProvider(store, () -> List.of(fallback), heldByAnyone);
    }

    @Test
    @DisplayName("R2-3: a store that throws runs the job's fallback, and the failure is thrown on to the scheduler")
    void aStoreThatThrowsRunsTheFallback() {
        CannotGetJdbcConnectionException down = new CannotGetJdbcConnectionException("no connection");
        when(store.lock(any())).thenThrow(down);

        assertThatThrownBy(() -> provider(name -> true).lock(config(JOB))).isSameAs(down);
        assertThat(fellBack).containsExactly(down);
    }

    @Test
    @DisplayName("R2-3: a lock another instance holds skips the job here and runs no fallback")
    void aLockHeldElsewhereIsSkippedQuietly() {
        when(store.lock(any())).thenReturn(Optional.empty());

        assertThat(provider(name -> true).lock(config(JOB))).isEmpty();
        assertThat(fellBack).isEmpty();
    }

    @Test
    @DisplayName("R2-3: 'not locked' with nobody holding the lock is a store failure ShedLock swallowed: fallback")
    void notLockedWithNoHolderRunsTheFallback() {
        when(store.lock(any())).thenReturn(Optional.empty());

        assertThat(provider(name -> false).lock(config(JOB))).isEmpty();
        assertThat(fellBack).hasSize(1);
    }

    @Test
    @DisplayName("R2-3: 'not locked' and the holder cannot even be read: fallback")
    void notLockedAndTheHolderUnreadableRunsTheFallback() {
        when(store.lock(any())).thenReturn(Optional.empty());
        IllegalStateException unreadable = new IllegalStateException("store gone");

        assertThat(provider(name -> {
            throw unreadable;
        }).lock(config(JOB))).isEmpty();
        assertThat(fellBack).containsExactly(unreadable);
    }

    @Test
    @DisplayName("a lock taken runs the job; another job's lock goes straight to the store, fallback or not")
    void aLockTakenOrAnotherJobIsUntouched() {
        SimpleLock taken = mock(SimpleLock.class);
        when(store.lock(any())).thenReturn(Optional.of(taken));
        assertThat(provider(name -> false).lock(config(JOB))).contains(taken);

        when(store.lock(any())).thenReturn(Optional.empty());
        assertThat(provider(name -> {
            throw new AssertionError("not asked for a job without a fallback");
        }).lock(config("another.job"))).isEmpty();
        assertThat(fellBack).isEmpty();
    }

    private static LockConfiguration config(String name) {
        return new LockConfiguration(Instant.now(), name, Duration.ofMinutes(5), Duration.ZERO);
    }
}
