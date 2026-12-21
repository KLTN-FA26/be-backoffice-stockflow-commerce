package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * The Accountant's reminder of cost sheets about to expire (ADR-0021; KE-HOACH 3.2c T1; B2.8): one notice a working
 * day, the SKUs in use first ({@link CostSheetNotices#remindExpiring}). It ticks every few minutes rather than at a
 * fixed hour so a day the application started late still gets its reminder; the run row of the day makes every later
 * tick, and a second instance after ShedLock let go, publish nothing.
 */
@Component
class CostSheetExpiryReminderJob {

    private static final Logger log = LoggerFactory.getLogger(CostSheetExpiryReminderJob.class);

    private final CostSheetNotices notices;
    private final Clock clock;

    CostSheetExpiryReminderJob(CostSheetNotices notices, Clock clock) {
        this.notices = notices;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.cost-sheet-notices-interval:PT5M}",
            initialDelayString = "${stockflow.order.cost-sheet-notices-initial-delay:PT1M}")
    @SchedulerLock(name = "order.costSheetExpiryReminder", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
    public void remind() {
        CostSheetNotices.Outcome outcome = notices.remindExpiring(clock.instant());
        if (outcome.ran()) {
            log.info("Cost sheets expiring, reminder of {}: {} sheet(s)", outcome.day(), outcome.sheets());
        }
    }
}
