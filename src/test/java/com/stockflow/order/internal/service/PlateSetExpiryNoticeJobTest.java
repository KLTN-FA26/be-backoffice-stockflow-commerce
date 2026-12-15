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
 * The job of {@link PlateSetExpiryNotices#announce} (B3.4): each tick asks for the announcements as of the clock's
 * moment, the service deciding which periods are due and not yet told; the method is public, scheduled and locked
 * across instances.
 */
class PlateSetExpiryNoticeJobTest {

    @Test
    @DisplayName("Each tick announces as of the clock; a tick with nothing new to tell is no error")
    void ticksAsOfTheClock() {
        PlateSetExpiryNotices notices = mock(PlateSetExpiryNotices.class);
        Instant now = Instant.parse("2026-12-16T01:30:00Z");
        LocalDate day = LocalDate.of(2026, 12, 16);
        when(notices.announce(now)).thenReturn(new PlateSetExpiryNotices.Outcome(day, 2),
                new PlateSetExpiryNotices.Outcome(day, 0));
        PlateSetExpiryNoticeJob job = new PlateSetExpiryNoticeJob(notices, Clock.fixed(now, ZoneOffset.UTC));

        job.announce();
        job.announce();

        verify(notices, times(2)).announce(now);
    }

    @Test
    @DisplayName("Public, scheduled, and locked so two instances never run it at once")
    void scheduledAndLocked() throws Exception {
        Method method = PlateSetExpiryNoticeJob.class.getMethod("announce");
        assertThat(Modifier.isPublic(method.getModifiers())).isTrue();
        assertThat(method.getAnnotation(Scheduled.class)).isNotNull();
        assertThat(method.getAnnotation(SchedulerLock.class).name()).isEqualTo("order.plateSetExpiryNotice");
    }
}
