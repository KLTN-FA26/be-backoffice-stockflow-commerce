package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs {@link QuoteExpiryReminderService#remindDue} on one instance at a time (quote follow-up A1). Hourly is enough: the
 * lead is days. A separate bean so the call goes through the service's transactional proxy; public, because a
 * non-public {@code @Scheduled} method is not advised by the scheduler lock. Bounded batches, the soonest to expire
 * first, so a backlog never starves the quotes about to lapse.
 */
@Component
class QuoteExpiryReminderJob {

    private static final Logger log = LoggerFactory.getLogger(QuoteExpiryReminderJob.class);
    static final int BATCH_SIZE = 200;

    private final QuoteExpiryReminderService reminders;

    QuoteExpiryReminderJob(QuoteExpiryReminderService reminders) {
        this.reminders = reminders;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.quote-follow-up.interval:PT1H}",
            initialDelayString = "${stockflow.order.quote-follow-up.initial-delay:PT3M}")
    @SchedulerLock(name = "order.quoteExpiryReminders", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
    public void remind() {
        int reminded = reminders.remindDue(BATCH_SIZE);
        if (reminded > 0) {
            log.info("Quote expiry reminders: {} quote(s) reminded", reminded);
        }
    }
}
