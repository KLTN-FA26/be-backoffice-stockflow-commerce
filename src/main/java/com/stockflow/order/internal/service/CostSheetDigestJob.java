package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * The Sales Manager's daily digest of new cost sheets (ADR-0021; KE-HOACH 3.2c T4; B2.8): at the policy's digest time
 * (08:00 Vietnam time unless changed) on a working day, one notice of the sheets saved since the last digest
 * ({@link CostSheetNotices#sendDigest}); none on a day with nothing new. It ticks every few minutes, so a change of the
 * digest time applies from the next day it is due and a late start still sends the day's digest; the run row of the
 * day makes every later tick publish nothing.
 */
@Component
class CostSheetDigestJob {

    private static final Logger log = LoggerFactory.getLogger(CostSheetDigestJob.class);

    private final CostSheetNotices notices;
    private final Clock clock;

    CostSheetDigestJob(CostSheetNotices notices, Clock clock) {
        this.notices = notices;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.cost-sheet-notices-interval:PT5M}",
            initialDelayString = "${stockflow.order.cost-sheet-notices-initial-delay:PT1M}")
    @SchedulerLock(name = "order.costSheetDigest", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
    public void digest() {
        CostSheetNotices.Outcome outcome = notices.sendDigest(clock.instant());
        if (outcome.ran()) {
            log.info("Cost sheet digest of {}: {} sheet(s)", outcome.day(), outcome.sheets());
        }
    }
}
