package com.stockflow.payment.internal.service;

import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.contracts.PaymentDueAtPacking;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.repository.HandoverGrantRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/** Customer reminders supplement the existing staff listeners and never participate in packing or handover checks. */
@Component
class PackingCustomerPaymentListener {
    private final InstallmentBook book;
    private final ApplicationEventPublisher events;
    private final HandoverGrantRepository grants;

    PackingCustomerPaymentListener(InstallmentBook book, ApplicationEventPublisher events,
                                   HandoverGrantRepository grants) {
        this.book = book;
        this.events = events;
        this.grants = grants;
    }

    @ApplicationModuleListener
    public void on(PaymentDueAtPacking event) {
        // A live grant of the shipment's batch changes only the wording of the reminders of what it lifts: still owed,
        // but no longer "pay to ship". An installment tied to no batch is never lifted and keeps the usual wording.
        boolean batchGranted = event.deliveryBatchId() != null
                && grants.liveBatches(event.orderId()).contains(event.deliveryBatchId());
        for (var i : book.ofOrder(event.orderId())) {
            // The release listener may still be queued; packing itself proves these goods are ready.
            if (i.milestone() == InstallmentMilestone.BEFORE_DELIVERY
                    && (event.deliveryBatchId() == null
                        ? i.deliveryBatchId() == null
                        : i.deliveryBatchId() == null || i.deliveryBatchId().equals(event.deliveryBatchId()))
                    && i.outstanding().signum() > 0
                    && i.status() != InstallmentStatus.CANCELLED) {
                events.publishEvent(new InstallmentReminderDue(i.id(), i.orderId(), i.customerId(),
                        i.contractNumber(), i.seq(), LocalDate.ofInstant(event.completedAt(),
                                InstallmentService.BUSINESS_ZONE), "PACKING", i.outstanding(), i.currency(),
                        event.shipmentId() + ":" + i.seq(), i.deliveryBatchSeq(), false,
                        batchGranted && InstallmentService.liftedByGrant(i, event.deliveryBatchId())));
            }
        }
    }
}
