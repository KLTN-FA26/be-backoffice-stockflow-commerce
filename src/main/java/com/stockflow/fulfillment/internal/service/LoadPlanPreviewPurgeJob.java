package com.stockflow.fulfillment.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

/**
 * Deletes the load plan previews (XEP-THU) whose time ran out. An expired preview can no longer be accepted (the
 * acceptance answers {@code LOAD_PLAN_PREVIEW_NOT_FOUND} from its {@code expires_at}), so this only keeps the table from
 * growing: each row can hold a megabyte of layout. Hourly at minute 15 unless
 * {@code stockflow.fulfillment.load-planning.preview-purge-cron} says otherwise; one instance runs it
 * ({@code @SchedulerLock}).
 */
@Component
class LoadPlanPreviewPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(LoadPlanPreviewPurgeJob.class);

    private final LoadPlanPreviewStore previews;
    private final Clock clock;
    private final TransactionTemplate tx;

    LoadPlanPreviewPurgeJob(LoadPlanPreviewStore previews, Clock clock, PlatformTransactionManager transactions) {
        this.previews = previews;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    @Scheduled(cron = "${stockflow.fulfillment.load-planning.preview-purge-cron:0 15 * * * *}")
    @SchedulerLock(name = "load-plan-preview-purge", lockAtMostFor = "PT10M")
    public void purgeExpired() {
        Integer purged = tx.execute(status -> previews.purgeExpired(clock.instant()));
        if (purged != null && purged > 0) {
            log.info("Load plan previews: purged {} expired preview(s)", purged);
        }
    }
}
