package com.stockflow.order.internal.domain;

/**
 * How Sales decided to deliver again the goods of a shipment that came back (WF-05 redelivery spec R2; kltn-docs 17
 * §4.15 step 64, D58 (3)). Stored as text in {@code ordering.delivery_failure_case.redelivery_mode} and
 * {@code ordering.delivery_failure_fee_suggestion.mode}, whose CHECKs list the same names.
 *
 * <p>Both keep the goods on their own delivery batch - a new shipment of the same order and batch, its payment
 * installments and its e-invoice the batch's own; they differ only in the trip that carries them, which is what the
 * redelivery fee is the price of.</p>
 */
public enum RedeliveryMode {
    /**
     * (a) A trip of its own. The order's next batch is not released until the redelivery is handed over (spec A9), so
     * the two cannot be loaded together by accident and a fee charged for a separate trip stays true.
     */
    OWN_TRIP,
    /**
     * (b) With the earliest batch after it not released yet: released with it in one step and loaded on the same
     * vehicle - a handover of one without the other is a partial shipment, which Sales decide on the order.
     */
    WITH_NEXT_BATCH
}
