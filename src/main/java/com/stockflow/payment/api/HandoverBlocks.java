package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What still holds each delivery batch of an order back from its handover (HOP-DONG-API-2 §C6 BS1; 15 BR-08, 17 §4.5):
 * the amount {@link PaymentService#dueBeforeHandover} answers for the batch, and the installments that make it up - the
 * unpaid ones on signing, and those before delivery tied to that batch or to none. Sales see it beside each batch of the
 * schedule, so they know what to collect before the warehouse may hand the goods over.
 *
 * <p>Read only, no lock: a view, never the handover's own check (which asks {@link PaymentService#dueBeforeHandover} under
 * the order's lock). One call per schedule.</p>
 */
public interface HandoverBlocks {

    /**
     * Each of {@code deliveryBatchIds} with what holds it back; {@code amountDue} is exactly
     * {@link PaymentService#dueBeforeHandover} of the batch. Every batch asked is a key, with zero due and no installment
     * when nothing holds it. Empty for an order without installments - one not paid by contract.
     * With a live batch grant the gate amount is zero while its unpaid installments remain in the evidence list.
     */
    Map<UUID, HandoverBlock> ofOrder(UUID orderId, Collection<UUID> deliveryBatchIds);

    /**
     * @param amountDue        what must be paid before the batch's goods leave; zero when nothing, and zero while a
     *                         live handover grant opens the batch
     * @param installments     the installments it is owed on, by seq - still listed under a grant: a grant changes
     *                         permission to leave, never the debt
     * @param handoverGrantId  the live handover grant that opened the batch before payment; null when none, so a reader
     *                         can tell "nothing owed" from "owed, but Sales let it leave"
     */
    record HandoverBlock(UUID deliveryBatchId, BigDecimal amountDue, String currency,
                         List<BlockingInstallment> installments, UUID handoverGrantId) {

        /** A batch no grant opened. */
        public HandoverBlock(UUID deliveryBatchId, BigDecimal amountDue, String currency,
                             List<BlockingInstallment> installments) {
            this(deliveryBatchId, amountDue, currency, installments, null);
        }

        public boolean handoverGranted() {
            return handoverGrantId != null;
        }
    }

    /**
     * One installment holding a batch back.
     *
     * @param milestone       {@code ON_SIGNING} or {@code BEFORE_DELIVERY}
     * @param deliveryBatchId the batch it is tied to; null for one tied to none, which holds every batch back
     * @param outstanding     what it still owes
     * @param dueDate         its due day; null for one before delivery, which has none
     * @param status          {@code NOT_DUE}, {@code DUE} or {@code PARTIALLY_PAID}
     */
    record BlockingInstallment(UUID installmentId, int seq, String milestone, UUID deliveryBatchId,
                               BigDecimal outstanding, LocalDate dueDate, String status) {
    }
}
