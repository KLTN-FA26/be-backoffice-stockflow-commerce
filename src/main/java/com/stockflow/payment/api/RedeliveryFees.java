package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The redelivery fee of a delivery failure case (WF-05 redelivery spec PR 2; kltn-docs 15 §4.10, BR-25; D58 (4)): the
 * price of the trip that carries again the goods of a shipment that came back, owed on a fee item of its own - milestone
 * {@code FAILED_TRIP_FEE}, used again for it (no longer written by the old failed-trip flow) - so it is collected and
 * counted like every other part of the contract.
 *
 * <p>Called by the order module when the trip delivering again has its outcome - delivered, or back again for a cause of
 * the customer's (owner decision 6; a decision withdrawn, a trip lost or damaged charges nothing) - in the transaction
 * that records it, after the order row is locked. Implemented here: the
 * installments are payment's, and {@code order} already depends on {@code payment :: api}.</p>
 */
public interface RedeliveryFees {

    /**
     * Review round 3: the facts of its trip no longer make redelivery fee item {@code feeInstallmentId} due - the item
     * is cancelled, paid or not, and stops being owed; what was paid on it is returned for the case to record as owed
     * back to the customer. Already cancelled: nothing more, zero.
     *
     * @return what had been paid on the item
     */
    java.math.BigDecimal cancel(UUID orderId, UUID feeInstallmentId, java.time.Instant at);

    /**
     * GT-44 (owner 14/12/2026): Sales withdrew, before its release, the decision of failure case {@code caseId} that
     * charged fee item {@code feeInstallmentId} - the item is cancelled, paid or not, and never invoiced. What was paid on
     * it becomes a sum payable to the customer (a {@code FEE_CANCELLED} payable: refunded, or kept as a credit, as the
     * customer chooses - 15 §4.5 steps 15-16b), not the D58 case's "owed back" figure. Already cancelled: nothing more.
     * In the caller's transaction, after the order's lock; the decision's withdrawal is written before this call (the
     * payable names a withdrawn decision, {@code payment.check_customer_payable}).
     *
     * @return what had been paid on the item, now payable to the customer; zero when nothing was
     */
    BigDecimal cancelWithdrawn(UUID orderId, UUID caseId, UUID feeInstallmentId, Instant at);

    /**
     * Opens a FAILED_TRIP_FEE item of the order's contract, due with three days to pay, for {@code net + taxAmount}; returns its id.
     * The case must name the item and that amount in the same transaction
     * ({@code payment.check_delivery_failure_fee_item}, checked at commit). Round 5 R5-2/R5-3 (owner): a fee charged
     * again after it was dropped is always a new item - a cancelled one never comes back, and what was paid on it is
     * not credited here; it stays owed back on the case until Accounting record the refund.
     *
     * <p>Round 6 m6-2: each such item takes one of the contract's 20 fee item numbers (21-40, shared with cancellation
     * and address-change fees). Past the last one this refuses with {@code CONTRACT_FEE_ITEMS_EXHAUSTED} (409), and
     * the outcome or correction that would charge the fee is refused with it.</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code CONTRACT_FEE_ITEMS_EXHAUSTED}
     */
    UUID charge(ChargeRedelivery command);

    /**
     * @param orderId   the order whose goods are delivered again; its contract is signed
     * @param caseId    the delivery failure case the fee was decided on
     * @param net       the fee before VAT, whole VND, &gt; 0
     * @param taxAmount its VAT at the rate fixed at the decision, whole VND, &gt;= 0
     * @param chargedBy who handed the goods over
     * @param chargedAt when
     */
    record ChargeRedelivery(UUID orderId, UUID caseId, BigDecimal net, BigDecimal taxAmount, UUID chargedBy,
                            Instant chargedAt) {
    }
}
