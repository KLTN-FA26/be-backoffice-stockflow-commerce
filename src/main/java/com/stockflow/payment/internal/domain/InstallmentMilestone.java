package com.stockflow.payment.internal.domain;

/**
 * When an installment falls due (kltn-docs 15 §4.1 step 2): at the signature, when the order is released to be shipped
 * ({@code BEFORE_DELIVERY}, which has no due day and blocks the handover until paid, BR-08), or when the goods are
 * delivered ({@code AFTER_DELIVERY}, the customer's receivable, due N days later, BR-09). The same names as the
 * contract's plan ({@code ordering.contract_payment_installment.milestone}).
 *
 * <p>{@code CANCELLATION_FEE} is no plan row's milestone: it marks the cancellation fee item (4B-9, 15 §4.6 step 18),
 * due from the day the order was cancelled or its rest closed. It sits here rather than in a separate "kind" because
 * the fee item is paid and counted exactly as an installment is (15 §5.1), and every reader that asks "which
 * milestone" already leaves it out by asking for its own.</p>
 *
 * <p>{@code FAILED_TRIP_FEE} is <b>the redelivery fee</b> (WF-05 redelivery spec PR 2; 15 §4.10, BR-25; D58 (4)),
 * revived: the price, with VAT, of the trip that carries again the goods of a shipment that came back for a cause of the
 * customer's, opened by {@code RedeliveryFeeService} when that trip has its outcome (delivered, or back again for a
 * cause of the customer's) - a decision withdrawn, or a trip the carrier lost or damaged, charges nothing. Q-19 had stopped making it because no contract clause allowed the charge (Luật Thương mại 2005 Điều
 * 300-304); the failed-delivery clause (R4) now does, and a contract without it takes a fee of 0. Its rules are those
 * the database always had for it: a fee item, never lowered by a closure, never refunded, its money
 * its own; cancelled only unpaid, when the delivery that made it due is corrected to a failure that is
 * not the customer's (review round 2 N4). Rows written before Q-19 - charged at the old decision - stay as they are.</p>
 *
 * <p>{@code ADDRESS_CHANGE_FEE} is the shipping surcharge agreed when the delivery address of a signed contract's order
 * changed (HOP-DONG-API-2 §C3.1, QUYET-DINH C3): opened at once by {@code AddressChangeFeeService}, for the surcharge
 * with its VAT. It is paid and counted as every fee item is - due at once, in the receivables and the credit exposure,
 * never blocking a handover - with one difference: it is a price of carriage, as the order's shipping fee line is, not
 * a fee the order owes whatever became of it. A whole cancellation, which always precedes the first label and so any
 * trip to the new address, cancels what is unpaid of it and counts what was paid on it as collected
 * ({@link #followsCancellation}); every other settlement leaves it owed (the fallback of §I (b), pending the owner).</p>
 */
public enum InstallmentMilestone {
    ON_SIGNING,
    BEFORE_DELIVERY,
    AFTER_DELIVERY,
    CANCELLATION_FEE,
    FAILED_TRIP_FEE,
    ADDRESS_CHANGE_FEE;

    /** A fee item rather than a row of the contract's plan ({@code ck_installment_fee_item}). */
    public boolean feeItem() {
        return this == CANCELLATION_FEE || this == FAILED_TRIP_FEE || this == ADDRESS_CHANGE_FEE;
    }

    /**
     * Whether a whole cancellation of the order cancels it while unpaid and counts what was paid on it as the money
     * collected (15 §4.6 step 18, BR-15): every row of the plan, and the address change surcharge, which follows the
     * shipping fee line a cancellation stops collecting. A cancellation fee item or a failed trip's never: the fee is
     * what is still owed whatever became of the order ({@code ck_installment_fee_item}).
     */
    public boolean followsCancellation() {
        return !feeItem() || this == ADDRESS_CHANGE_FEE;
    }
}
