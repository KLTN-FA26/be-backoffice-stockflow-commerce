package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The job of {@link CostSheetNotices#remindExpiring} (B2.8): each tick asks for the run as of the clock's moment, the
 * service deciding whether it is due; the method is public, scheduled and locked across instances.
 */
class CostSheetExpiryReminderJobTest {

    @Test
    @DisplayName("Each tick runs the notice as of the clock; a run not due or already made that day is no error")
    void ticksAsOfTheClock() {
        CostSheetNotices notices = mock(CostSheetNotices.class);
        Instant now = Instant.parse("2026-12-16T01:30:00Z");
        when(notices.remindExpiring(now)).thenReturn(new CostSheetNotices.Outcome(true, LocalDate.of(2026, 12, 16), 3),
                new CostSheetNotices.Outcome(false, LocalDate.of(2026, 12, 16), 0));
        CostSheetExpiryReminderJob job = new CostSheetExpiryReminderJob(notices, Clock.fixed(now, ZoneOffset.UTC));

        job.remind();
        job.remind();

        verify(notices, times(2)).remindExpiring(now);
    }

    @Test
    @DisplayName("Public, scheduled, and locked so two instances never run it at once")
    void scheduledAndLocked() throws Exception {
        Method method = CostSheetExpiryReminderJob.class.getMethod("remind");
        assertThat(Modifier.isPublic(method.getModifiers())).isTrue();
        assertThat(method.getAnnotation(Scheduled.class)).isNotNull();
        assertThat(method.getAnnotation(SchedulerLock.class).name()).isEqualTo("order.costSheetExpiryReminder");
    }
}
