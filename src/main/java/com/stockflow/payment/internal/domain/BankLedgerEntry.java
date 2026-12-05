package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One bank transaction as the ledger lists it: what the bank reported, and the document it was matched to.
 *
 * @param providerTransactionId SePay's id
 * @param gateway               the bank SePay names in what it sent; null when it names none
 * @param subAccount            SePay's sub-account (virtual account) when it names one
 * @param sepayBalance          the account's balance after it as SePay reports it; null when SePay sent none
 * @param status                where the transaction stands ({@link #match()} turns it into the ledger's one value)
 * @param receiptId             the receipt recorded from it (money in)
 * @param receiptReference      that receipt's statement reference
 * @param refundRecordId        the refund record it paid (money out)
 * @param refundReference       that refund record's statement reference
 * @param orderNumber           the order the receipt paid or the refund is of; several orders joined by a comma
 * @param customerId            the customer of the receipt or the refund; for money still unmatched, the customer the
 *                              content hints at, when it hints at one
 */
public record BankLedgerEntry(UUID id, Instant transactionAt, String providerTransactionId, String content,
                              String gateway, String bankReference, String subAccount,
                              BankTransfer.Direction direction, BigDecimal amount, BigDecimal sepayBalance,
                              BankTransactionStatus status, UUID receiptId, String receiptReference,
                              UUID refundRecordId, String refundReference, String orderNumber, UUID customerId) {

    public BankLedgerEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(transactionAt, "transactionAt");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(status, "status");
    }

    public BankMatch match() {
        return BankMatch.of(direction, status);
    }

    /** What the bank's balance moves by: plus for money in, minus for money out. */
    public BigDecimal signedAmount() {
        return direction == BankTransfer.Direction.IN ? amount : amount.negate();
    }
}
