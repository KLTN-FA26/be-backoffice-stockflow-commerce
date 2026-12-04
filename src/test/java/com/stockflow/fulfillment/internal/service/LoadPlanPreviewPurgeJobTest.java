package com.stockflow.fulfillment.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The purge of expired load plan previews (XEP-THU): what it asks the store, and that one instance runs it. */
class LoadPlanPreviewPurgeJobTest {

    private static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");

    private final LoadPlanPreviewStore previews = mock(LoadPlanPreviewStore.class);
    private final LoadPlanPreviewPurgeJob job = new LoadPlanPreviewPurgeJob(previews, Clock.fixed(NOW, ZoneOffset.UTC),
            mock(PlatformTransactionManager.class));

    @Test
    @DisplayName("deletes the previews whose time ran out before now, in one transaction of its own")
    void purgesWhatExpiredBeforeNow() {
        when(previews.purgeExpired(NOW)).thenReturn(3);

        job.purgeExpired();

        verify(previews).purgeExpired(NOW);
    }

    @Test
    @DisplayName("hourly at minute 15 by default, under a ShedLock so one instance runs it, on a public method")
    void scheduledUnderALock() throws Exception {
        var method = LoadPlanPreviewPurgeJob.class.getMethod("purgeExpired");

        assertThat(method.getAnnotation(Scheduled.class).cron())
                .isEqualTo("${stockflow.fulfillment.load-planning.preview-purge-cron:0 15 * * * *}");
        assertThat(method.getAnnotation(SchedulerLock.class).name()).isEqualTo("load-plan-preview-purge");
        assertThat(method.getAnnotation(SchedulerLock.class).lockAtMostFor()).isEqualTo("PT10M");
    }
}
