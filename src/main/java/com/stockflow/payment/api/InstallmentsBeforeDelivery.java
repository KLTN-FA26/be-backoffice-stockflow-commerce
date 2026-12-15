package com.stockflow.payment.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The installments an order's goods wait for before they leave, each with when it was paid in full - what the order's
 * progress by delivery batch shows as its "Thanh toán" step (kltn-docs 15 BR-07, BR-08; quote rework plan §8.2: "ngày
 * trả đủ đợt"). Read-only, for the order module, which knows the batches; the money itself stays here.
 *
 * <p>The same installments {@link PaymentService#dueBeforeHandover} weighs: those on signing, and those before delivery,
 * tied to a batch or to none. Never an amount: the progress is shown to the customer too, and what a step waits for is
 * the installment, not a figure.</p>
 */
public interface InstallmentsBeforeDelivery {

    /**
     * Every installment of the order paid before its goods leave, not cancelled, by its sequence. One statement; empty
     * for an order without installments.
     */
    List<Due> of(UUID orderId);

    /**
     * @param deliveryBatchId the batch an installment before delivery is tied to; null on signing, or tied to none
     * @param milestone       {@code ON_SIGNING} or {@code BEFORE_DELIVERY}
     * @param status          {@code NOT_DUE}, {@code DUE}, {@code PARTIALLY_PAID} or {@code PAID}
     * @param dueDate         the day it falls due; null while it is not reached
     * @param paidAt          when it was paid in full; null while it is not
     */
    record Due(UUID deliveryBatchId, String milestone, String status, LocalDate dueDate, Instant paidAt) {

        public boolean paid() {
            return "PAID".equals(status);
        }
    }
}
