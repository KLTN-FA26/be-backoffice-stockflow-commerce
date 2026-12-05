package com.stockflow.payment.internal.domain;

/**
 * Where one bank transaction stands in the bank ledger: one value per row (owner decision 2026-12-05). Worked out from
 * the transaction's direction and {@link BankTransactionStatus}, never stored.
 *
 * <ul>
 *   <li>{@code MATCHED} - money in, a receipt was recorded from it ("đã khớp").</li>
 *   <li>{@code REFUND_MATCHED} - money out, matched to a refund record ("khớp hoàn tiền").</li>
 *   <li>{@code UNMATCHED} - kept or waiting for review, in either direction ("chưa khớp").</li>
 *   <li>{@code IGNORED} - the Accountant decided it is nobody's payment or refund here ("bỏ qua").</li>
 * </ul>
 */
public enum BankMatch {
    MATCHED,
    UNMATCHED,
    REFUND_MATCHED,
    IGNORED;

    /** The ledger's value for a transaction going {@code direction} in {@code status}. */
    public static BankMatch of(BankTransfer.Direction direction, BankTransactionStatus status) {
        return switch (status) {
            case APPLIED -> direction == BankTransfer.Direction.OUT ? REFUND_MATCHED : MATCHED;
            case RECEIVED, NEEDS_REVIEW -> UNMATCHED;
            case IGNORED -> IGNORED;
        };
    }
}
