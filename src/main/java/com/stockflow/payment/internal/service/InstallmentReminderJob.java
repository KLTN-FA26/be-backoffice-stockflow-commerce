package com.stockflow.payment.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** A separate bean enters the transaction proxy and one instance selects each morning's reminders. */
@Component
class InstallmentReminderJob {
    private final InstallmentReminderService reminders;
    InstallmentReminderJob(InstallmentReminderService reminders) {
        this.reminders = reminders;
    }

    @Scheduled(cron = "${stockflow.payment.reminders.cron:0 0 7 * * *}", zone = BusinessCalendar.ZONE_NAME)
    @SchedulerLock(name = "payment.installment-reminders", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
    public void scan() {
        reminders.remind();
    }
}
