package com.stockflow.order.api;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Where an order's live contract stands on its way to signing, for another module to say who it waits on. Read only.
 *
 * <p>The back-office assistant's "why is this order not moving" read every order not signed yet from its status alone:
 * DRAFT meant "Sales must send the contract", PENDING_CONTRACT "the customer must sign". Since then a draft may wait
 * for accounting's credit decision (15 BR-11) or for a Sales Manager's approval of its terms (QĐ-4), and a contract the
 * customer signed waits for the company's signer: the order's status no longer says whose move it is, and the answer
 * blamed Sales or the customer for a wait that was accounting's or the manager's. These are the contract's own facts,
 * nothing more - no amount, no figure of the credit check, no customer data, no reviewer's note - so a caller may show
 * them to anyone who may read the order.</p>
 */
public interface ContractProgress {

    /** The order's live contract (any status but CANCELLED; 14 BR-12: at most one); empty when it has none. */
    Optional<Progress> of(UUID orderId);

    /**
     * @param status              DRAFT, SENT, CUSTOMER_SIGNED, SIGNED, COMPLETED or LIQUIDATED, the order module's names
     * @param creditReviewPending a draft not sent because its credit check failed, waiting for accounting (15 BR-11;
     *                            {@code sales_contract.credit_review = PENDING})
     * @param latestCreditReview  the outcome of the contract's latest submission to accounting - PENDING, APPROVED,
     *                            REJECTED or WITHDRAWN - or null when it was never submitted
     * @param termsReview         NONE, PENDING, APPROVED or REJECTED: the Sales Manager's approval of terms that
     *                            deviate from the standard ones (QĐ-4)
     * @param signBy              the day the customer is to sign by; null when none was set
     */
    record Progress(String status, boolean creditReviewPending, String latestCreditReview, String termsReview,
                    LocalDate signBy) {
    }
}
