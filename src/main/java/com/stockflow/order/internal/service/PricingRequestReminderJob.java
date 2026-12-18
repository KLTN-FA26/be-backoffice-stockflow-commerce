package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The pricing requests' step reminders (quote rework 18/12, HOP-DONG-API §13): before the step a request waits in is
 * due its holder is reminded ({@code PricingRequestStepDueSoon}: the coordinator for routing, the Accountant for
 * costing), and once it is due they are told it is overdue ({@code PricingRequestStepOverdue}). Each is sent once per
 * step - its moment is written in the same transaction as the event ({@code route_reminded_at} ... written once), so a
 * second run, or a second instance after ShedLock let go, finds nothing to send. Bounded batches, earliest due first.
 */
@Component
class PricingRequestReminderJob {

    private static final Logger log = LoggerFactory.getLogger(PricingRequestReminderJob.class);
    static final int BATCH_SIZE = 200;

    private final PricingRequestService requests;
    private final Duration lead;

    PricingRequestReminderJob(PricingRequestService requests,
                              @Value("${stockflow.order.pricing-request-reminder-lead:PT2H}") Duration lead) {
        this.requests = requests;
        this.lead = lead;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.pricing-request-reminder-interval:PT5M}")
    @SchedulerLock(name = "order.pricingRequestReminders", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
    public void sendReminders() {
        PricingRequestService.Notices sent = requests.sendNotices(lead, BATCH_SIZE);
        if (sent.dueSoon() + sent.overdue() > 0) {
            log.info("Pricing request step reminders: {} due soon, {} overdue", sent.dueSoon(), sent.overdue());
        }
    }
}
