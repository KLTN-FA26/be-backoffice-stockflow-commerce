package com.stockflow.payment.internal.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The transfers the bank feed reported, in and out ({@code payment.bank_transaction}): the port the bank-feed services
 * work through.
 */
public interface BankTransactionLog {

    /** A page of transfers, newest first by when the bank booked them. */
    record Page(List<BankTransaction> rows, long total) {
    }

    /**
     * Keeps a transfer just reported, unless the same transfer is kept already - by SePay's id or by its
     * {@linkplain BankTransfer#dedupeKey() dedupe key}. Never throws on a repeat, so two copies of one call arriving
     * together keep one row.
     *
     * @return true when this call kept it; false when it was a repeat
     */
    boolean keep(BankTransaction transaction);

    /** The kept transfer this one repeats: by SePay's id first, else by its dedupe key. */
    Optional<BankTransaction> findSame(BankTransaction.Provider provider, String providerTransactionId,
                                       String dedupeKey);

    Optional<BankTransaction> find(UUID id);

    /** {@code SELECT ... FOR UPDATE}: always the first lock a bank-feed write takes, before the orders'. */
    Optional<BankTransaction> lock(UUID id);

    /** The transfer a receipt was recorded from, locked; empty for a receipt the Accountant recorded by hand. */
    Optional<BankTransaction> lockByReceipt(UUID receiptId);

    /** The outgoing transfer a refund record was matched to, locked; empty when it was matched to none. */
    Optional<BankTransaction> lockByRefundRecord(UUID refundRecordId);

    /** Outgoing transfers that matched no refund when they arrived (NEEDS_REVIEW), oldest first: for the nightly re-match. */
    List<UUID> unmatchedOutgoing();

    BankTransaction save(BankTransaction transaction);

    /** What SePay sent for it, as kept. */
    Optional<String> raw(UUID id);

    /**
     * The transfer a receipt was recorded from, as the receipt's screens show it (owner decision 2026-12-05: money
     * received opens down to the bank's data).
     *
     * @param gateway the bank SePay names in what it sent; null when it names none
     */
    record ReceiptTransfer(UUID receiptId, UUID transactionId, String providerTransactionId, String bankReference,
                           String gateway, Instant transactionAt) {
    }

    /** The transfers these receipts were recorded from, by receipt; a receipt recorded by hand is absent. */
    java.util.Map<UUID, ReceiptTransfer> transfersOfReceipts(Collection<UUID> receiptIds);

    /** RECEIVED transfers kept before {@code before}: left by a failure, for the catch-up to handle again. */
    List<UUID> stranded(Instant before);

    /**
     * Transfers in {@code statuses} (all when empty) going {@code direction} (both ways when null), newest first;
     * {@code amount}, when given, keeps the transfers of exactly that much (audit bo-25: the Accountant finds a transfer
     * by the sum the customer says they sent).
     */
    Page search(Collection<BankTransactionStatus> statuses, BankTransfer.Direction direction, Instant from,
                Instant to, java.math.BigDecimal amount, int page, int size);

    /**
     * The installments whose contract is one of {@code contractNumbers} and whose seq is {@code seq}: what a transfer's
     * {@link TransferReference} may mean.
     */
    List<UUID> installmentsNamed(Collection<String> contractNumbers, int seq);
}
