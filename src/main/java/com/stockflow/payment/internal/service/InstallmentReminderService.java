package com.stockflow.payment.internal.service;

import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentReminderRule;
import com.stockflow.payment.internal.domain.InstallmentReminders;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;

/** Selecting reminders writes only delivery intent, never financial overdue or order state. */
@Service
public class InstallmentReminderService {
    private final InstallmentReminders reminders;
    private final InstallmentBook book;
    private final InstallmentOrders orders;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    InstallmentReminderService(InstallmentReminders reminders, InstallmentBook book, InstallmentOrders orders,
                               ApplicationEventPublisher events, Clock clock) {
        this.reminders = reminders;
        this.book = book;
        this.orders = orders;
        this.events = events;
        this.clock = clock;
    }

    @Transactional
    public int remind() {
        LocalDate today = LocalDate.now(clock.withZone(InstallmentService.BUSINESS_ZONE));
        int sent = 0;
        for (var candidate : reminders.candidates(today)) {
            var i = book.find(candidate.installmentId()).orElse(null);
            if (i == null || i.outstanding().signum() <= 0) {
                continue;
            }
            boolean creditHeld = orders.find(i.orderId()).map(o -> o.creditHeld()).orElse(false);
            var kind = InstallmentReminderRule.due(i.dueDate(), candidate.remindFrom(), i.status(), today);
            if (creditHeld && kind.filter(k -> k == InstallmentReminderRule.Kind.ONE_DAY_OVERDUE
                    || k == InstallmentReminderRule.Kind.SEVEN_DAYS_OVERDUE).isEmpty()) {
                continue;
            }
            // An installment that fell due today already sent its "due" notice; a "three days before" on the same
            // morning would only repeat it.
            if (kind.filter(k -> k == InstallmentReminderRule.Kind.THREE_DAYS_BEFORE).isPresent()
                    && i.reachedAt() != null
                    && LocalDate.ofInstant(i.reachedAt(), InstallmentService.BUSINESS_ZONE).equals(today)) {
                continue;
            }
            LocalDate date = i.dueDate() == null ? candidate.remindFrom() : i.dueDate();
            if (kind.isPresent() && reminders.claim(i.id(), kind.get(), date)) {
                events.publishEvent(new InstallmentReminderDue(i.id(), i.orderId(), i.customerId(),
                        i.contractNumber(), i.seq(), date, kind.get().name(), i.outstanding(), i.currency(), creditHeld));
                sent++;
            }
        }
        return sent;
    }
}
