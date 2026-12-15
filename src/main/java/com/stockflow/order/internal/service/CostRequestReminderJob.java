package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The pricing requests' reminders (BR-Q20; KE-HOACH 3.6): two hours before a request is due the Accountant is reminded
 * ({@code CostRequestDueSoon}), and once it is due and still open they are reminded again and the Sales Manager told
 * ({@code CostRequestOverdue}). Each is sent once per request - its moment is written in the same transaction as the
 * event ({@code reminded_at}, {@code overdue_notified_at}, written once), so a second run, or a second instance after
 * ShedLock let go, finds nothing to send. Bounded batches, earliest due first; one instance at a time.
 */
@Component
class CostRequestReminderJob {

    private static final Logger log = LoggerFactory.getLogger(CostRequestReminderJob.class);
    static final int BATCH_SIZE = 200;

    private final CostRequestService costRequests;
    private final Duration lead;

    CostRequestReminderJob(CostRequestService costRequests,
                           @Value("${stockflow.order.cost-request-reminder-lead:PT2H}") Duration lead) {
        this.costRequests = costRequests;
        this.lead = lead;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.cost-request-reminder-interval:PT5M}")
    @SchedulerLock(name = "order.costRequestReminders", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
    public void sendReminders() {
        CostRequestService.Notices sent = costRequests.sendNotices(lead, BATCH_SIZE);
        if (sent.dueSoon() + sent.overdue() > 0) {
            log.info("Pricing request reminders: {} due soon, {} overdue", sent.dueSoon(), sent.overdue());
        }
    }
}
