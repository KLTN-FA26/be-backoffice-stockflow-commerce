package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;

/**
 * When money that went out of the bank account is the refund the Accountant recorded (owner decision 2026-12-05, rule
 * L1): the transfer's bank reference equals the refund record's statement reference, spelled as 15 BR-03 compares
 * references ({@link PaymentReceipt#normalize}: case and whitespace aside), and the amounts are equal. Nothing else -
 * never the transfer's content, which people write however they like.
 *
 * <p>One place states it, so the two directions of the match (the transfer arrives after the refund was recorded, the
 * refund is recorded after the transfer arrived) cannot drift apart. The SQL that finds candidates
 * ({@code RefundMatchesAdapter}) spells the same rule and only narrows the search: what it finds is checked here, under
 * the locks, before anything is linked.</p>
 */
public final class RefundMatch {

    private RefundMatch() {
    }

    /**
     * Whether {@code transfer} still waits for a refund and is the money of {@code refund}: a live (RECORDED) record, the
     * same reference and the same amount.
     */
    public static boolean matches(BankTransaction transfer, RefundRecord refund) {
        return refund.status() == RefundRecord.Status.RECORDED
                && matches(transfer, refund.reference(), refund.amount());
    }

    /** Whether {@code transfer} waits for a refund and carries exactly this reference and amount. */
    public static boolean matches(BankTransaction transfer, String refundReference, BigDecimal refundAmount) {
        String reference = transfer.transfer().bankReference();
        return transfer.waitsForRefund()
                && reference != null && refundReference != null
                && !PaymentReceipt.normalize(reference).isEmpty()
                && PaymentReceipt.normalize(reference).equals(PaymentReceipt.normalize(refundReference))
                && refundAmount != null && transfer.amount().compareTo(refundAmount) == 0;
    }
}
