package com.stockflow.payment.internal.service;

import com.stockflow.contracts.InstallmentDue;
import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.Installment;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDate;

/** Fee cards follow the same event path as plan cards without involving receipt or settlement arithmetic. */
final class InstallmentDuePublisher {
    private InstallmentDuePublisher() { }

    static void publish(ApplicationEventPublisher events, InstallmentOrders orders, Installment i) {
        if (orders == null || !orders.find(i.orderId()).map(o -> o.creditHeld()).orElse(false)) {
            publish(events, i);
        }
    }

    static void publish(ApplicationEventPublisher events, Installment i) {
        events.publishEvent(new InstallmentDue(i.id(), i.contractId(), i.contractNumber(), i.orderId(),
                i.customerId(), i.seq(), i.dueDate(), i.reachedAt()));
        if (i.outstanding().signum() > 0) {
            LocalDate date = i.dueDate() == null
                    ? LocalDate.ofInstant(i.reachedAt(), InstallmentService.BUSINESS_ZONE).plusDays(3) : i.dueDate();
            events.publishEvent(new InstallmentReminderDue(i.id(), i.orderId(), i.customerId(), i.contractNumber(),
                    i.seq(), date, "DUE", i.outstanding(), i.currency()));
        }
    }
}
