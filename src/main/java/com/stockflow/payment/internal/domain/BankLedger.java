package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The bank ledger of a period, worked out from what the bank reported (owner decision 2026-12-05, rules L3 and L4): the
 * account's transactions oldest first, the balance at the start of the period, and from them the running balance, the
 * totals and the reconciliation checks. Pure arithmetic: reading the rows is the adapter's, so every figure here can be
 * tested with a handful of transactions of known sums.
 *
 * <p><b>The balance is the bank's movements added up</b>, starting from the figure the Accountant typed from the bank
 * statement ({@link BankOpeningBalance}); it is never a sum of receipts. Without such a figure there is no opening, no
 * closing and no running balance ({@code null}), and the rows are still listed.</p>
 *
 * <p>The checks do not repair anything: each carries the numbers it compared so the screen can show the calculation, and
 * {@code ok} is {@code null} when it cannot be judged (no opening balance, or SePay sent no balance).</p>
 */
public final class BankLedger {

    /** A sum of money and how many transactions make it. */
    public record Total(BigDecimal amount, long count) {

        static Total none() {
            return new Total(BigDecimal.ZERO, 0);
        }

        Total plus(BigDecimal more) {
            return new Total(amount.add(more), count + 1);
        }
    }

    /** One transaction with the balance after it; {@code balance} is null without an opening balance. */
    public record Row(BankLedgerEntry entry, BigDecimal balance) {
    }

    /** Check 1: what the balance moved by is what came in less what went out. */
    public record BalanceMoves(Boolean ok, BigDecimal opening, BigDecimal in, BigDecimal out, BigDecimal closing) {
    }

    /** Check 2: the closing balance is the balance SePay reports after the period's last transaction. */
    public record SepayBalance(Boolean ok, BigDecimal closing, BigDecimal sepay) {
    }

    /** Check 3: money in is made of what was matched, what is not matched yet and what was ignored. */
    public record InByMatch(boolean ok, BigDecimal in, BigDecimal matched, BigDecimal unmatched, BigDecimal ignored) {
    }

    /** Check 4: receipts recorded by hand in the period, with no bank transaction behind them. */
    public record ManualReceipts(long count, BigDecimal amount) {
    }

    public record Checks(BalanceMoves balanceMoves, SepayBalance sepayBalance, InByMatch inByMatch,
                         ManualReceipts manualReceipts) {
    }

    private final LocalDate from;
    private final LocalDate to;
    private final BankOpeningBalance.Opening opening;
    private final Total in;
    private final Total out;
    private final BigDecimal closing;
    private final Map<BankMatch, Total> byMatch;
    private final List<Row> rowsOldestFirst;
    private final Checks checks;

    private BankLedger(LocalDate from, LocalDate to, BankOpeningBalance.Opening opening, Total in, Total out,
                       BigDecimal closing, Map<BankMatch, Total> byMatch, List<Row> rowsOldestFirst, Checks checks) {
        this.from = from;
        this.to = to;
        this.opening = opening;
        this.in = in;
        this.out = out;
        this.closing = closing;
        this.byMatch = byMatch;
        this.rowsOldestFirst = rowsOldestFirst;
        this.checks = checks;
    }

    /**
     * @param opening        the balance at the start of the period; null when the Accountant typed none on or before it
     * @param oldestFirst    the account's transactions of the period in the order the bank booked them
     * @param manualReceipts the receipts recorded by hand in the period, no transaction behind them
     */
    public static BankLedger of(LocalDate from, LocalDate to, BankOpeningBalance.Opening opening,
                                List<BankLedgerEntry> oldestFirst, ManualReceipts manualReceipts) {
        Objects.requireNonNull(manualReceipts, "manualReceipts");
        Total in = Total.none();
        Total out = Total.none();
        Map<BankMatch, Total> byMatch = new EnumMap<>(BankMatch.class);
        for (BankMatch match : BankMatch.values()) {
            byMatch.put(match, Total.none());
        }
        BigDecimal inMatched = BigDecimal.ZERO;
        BigDecimal inUnmatched = BigDecimal.ZERO;
        BigDecimal inIgnored = BigDecimal.ZERO;
        List<Row> rows = new ArrayList<>(oldestFirst.size());
        BigDecimal running = opening == null ? null : opening.balance();
        for (BankLedgerEntry entry : oldestFirst) {
            if (entry.direction() == BankTransfer.Direction.IN) {
                in = in.plus(entry.amount());
            } else {
                out = out.plus(entry.amount());
            }
            BankMatch match = entry.match();
            byMatch.put(match, byMatch.get(match).plus(entry.amount()));
            if (entry.direction() == BankTransfer.Direction.IN) {
                switch (match) {
                    case MATCHED -> inMatched = inMatched.add(entry.amount());
                    case UNMATCHED -> inUnmatched = inUnmatched.add(entry.amount());
                    case IGNORED -> inIgnored = inIgnored.add(entry.amount());
                    case REFUND_MATCHED -> throw new IllegalStateException("Money coming in is never refund matched");
                }
            }
            if (running != null) {
                running = running.add(entry.signedAmount());
            }
            rows.add(new Row(entry, running));
        }
        BigDecimal openingBalance = opening == null ? null : opening.balance();
        BigDecimal closing = openingBalance == null ? null : openingBalance.add(in.amount()).subtract(out.amount());
        Checks checks = new Checks(
                new BalanceMoves(closing == null ? null
                        : closing.subtract(openingBalance).compareTo(in.amount().subtract(out.amount())) == 0,
                        openingBalance, in.amount(), out.amount(), closing),
                sepayCheck(closing, oldestFirst),
                new InByMatch(in.amount().compareTo(inMatched.add(inUnmatched).add(inIgnored)) == 0, in.amount(),
                        inMatched, inUnmatched, inIgnored),
                manualReceipts);
        return new BankLedger(from, to, opening, in, out, closing, byMatch, List.copyOf(rows), checks);
    }

    /** SePay's balance after the period's last transaction, whenever SePay sent one; else nothing to compare with. */
    private static SepayBalance sepayCheck(BigDecimal closing, List<BankLedgerEntry> oldestFirst) {
        BigDecimal sepay = oldestFirst.isEmpty() ? null : oldestFirst.getLast().sepayBalance();
        Boolean ok = closing == null || sepay == null ? null : closing.compareTo(sepay) == 0;
        return new SepayBalance(ok, closing, sepay);
    }

    public LocalDate from() { return from; }
    public LocalDate to() { return to; }
    /** The balance at the start of the period; null when the Accountant typed none on or before its first day. */
    public BankOpeningBalance.Opening opening() { return opening; }
    public Total in() { return in; }
    public Total out() { return out; }
    /** Opening plus what came in less what went out; null without an opening balance. */
    public BigDecimal closing() { return closing; }
    /** Every transaction of the period under exactly one {@link BankMatch}. */
    public Map<BankMatch, Total> byMatch() { return byMatch; }
    public List<Row> rowsOldestFirst() { return rowsOldestFirst; }
    public Checks checks() { return checks; }

    /** The rows the screen shows: the latest transaction first, each with the balance after it. */
    public List<Row> rowsNewestFirst() {
        return rowsOldestFirst.reversed();
    }
}
