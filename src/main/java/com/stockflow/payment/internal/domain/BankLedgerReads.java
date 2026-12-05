package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the bank ledger reads from the bank feed's transactions and from the receipts, for one account (rule L5: the
 * company's receiving account; a transaction SePay gave no account for counts too). Reading only, one statement a
 * figure; the arithmetic is {@link BankLedger}'s.
 */
public interface BankLedgerReads {

    /**
     * The account's transactions booked from {@code from} (inclusive) to {@code to} (exclusive), oldest first - by the time
     * the bank booked them, then in the order they were kept - with the document each was matched to.
     *
     * @param account the account number without spaces; null reads every account (no company account configured)
     * @param limit   at most this many rows
     */
    List<BankLedgerEntry> entries(String account, Instant from, Instant to, int limit);

    /** What came in and what went out between two instants ({@code since} inclusive, {@code before} exclusive). */
    Flows flows(String account, Instant since, Instant before);

    /** What moved the balance: money in, money out. */
    record Flows(BigDecimal in, BigDecimal out) {
    }

    /**
     * SePay's balance after the last transaction before {@code before}; null when there is none or SePay sent no balance
     * with it.
     */
    BigDecimal sepayBalanceBefore(String account, Instant before);

    /** The receipts RECORDED with a received day in the period and no bank transaction behind them: count and sum. */
    BankLedger.ManualReceipts manualReceipts(LocalDate from, LocalDate to);

    /** A page of the same receipts, the latest received first. */
    ManualReceiptPage manualReceiptPage(LocalDate from, LocalDate to, int page, int size);

    /** One receipt recorded by hand. */
    record ManualReceipt(UUID id, String reference, LocalDate receivedOn, BigDecimal amount, UUID customerId,
                         String note, UUID recordedBy, Instant recordedAt) {
    }

    record ManualReceiptPage(List<ManualReceipt> rows, long total) {
    }
}
