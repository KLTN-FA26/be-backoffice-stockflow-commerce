package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every hour, on one instance at a time: reminds the customers of print sample rounds waiting for their answer longer
 * than {@code stockflow.order.sample-reminder.after-days} (D134), each round at most once a day
 * ({@link ProductionSampleService#remindWaiting}). Hourly, not daily, so a round passing the limit is reminded the same
 * day and a missed run costs an hour; the claim makes every further run of the day a no-op for it. A separate bean so
 * the call goes through the service's transactional proxy; the method is public because a non-public
 * {@code @Scheduled} method is not advised by the scheduler lock.
 */
@Component
class SampleRoundReminderJob {

    private final ProductionSampleService samples;

    SampleRoundReminderJob(ProductionSampleService samples) {
        this.samples = samples;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.sample-reminder.interval:PT1H}",
            initialDelayString = "${stockflow.order.sample-reminder.initial-delay:PT3M}")
    @SchedulerLock(name = "order.sampleRoundReminder", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
    public void remind() {
        samples.remindWaiting();
    }
}
