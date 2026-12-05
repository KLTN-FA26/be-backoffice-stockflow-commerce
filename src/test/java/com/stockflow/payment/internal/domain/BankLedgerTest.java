package com.stockflow.payment.internal.domain;

import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bank ledger rules L3 and L4 on a handful of transactions of known sums: the running balance, the totals by match, and
 * the four checks.
 */
class BankLedgerTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 5);
    private static final Instant T0 = Instant.parse("2026-12-01T02:00:00Z");
    private static final BankLedger.ManualReceipts NO_MANUAL = new BankLedger.ManualReceipts(0, BigDecimal.ZERO);

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static BankOpeningBalance.Opening opening(String balance) {
        return new BankOpeningBalance.Opening(d(balance), BankOpeningBalance.Source.ENTERED, FROM, Identifiers.newId(),
                T0, null, null);
    }

    private static BankLedgerEntry entry(int minute, BankTransfer.Direction direction, String amount,
                                         BankTransactionStatus status, String sepayBalance) {
        UUID id = Identifiers.newId();
        return new BankLedgerEntry(id, T0.plusSeconds(minute * 60L), "S" + minute, "content", "Vietcombank", "FT" + minute,
                null, direction, d(amount), sepayBalance == null ? null : d(sepayBalance), status, null, null, null,
                null, null, null);
    }

    /** 1,000 in (matched), 400 out (refund matched), 250 in (waiting), 100 in (ignored), 50 out (waiting). */
    private static List<BankLedgerEntry> day() {
        return List.of(
                entry(1, BankTransfer.Direction.IN, "1000", BankTransactionStatus.APPLIED, "6000"),
                entry(2, BankTransfer.Direction.OUT, "400", BankTransactionStatus.APPLIED, "5600"),
                entry(3, BankTransfer.Direction.IN, "250", BankTransactionStatus.NEEDS_REVIEW, "5850"),
                entry(4, BankTransfer.Direction.IN, "100", BankTransactionStatus.IGNORED, "5950"),
                entry(5, BankTransfer.Direction.OUT, "50", BankTransactionStatus.RECEIVED, "5900"));
    }

    @Test
    @DisplayName("running balance from the opening, in and out; rows newest first; closing = opening + in - out")
    void runningBalanceAndClosing() {
        BankLedger ledger = BankLedger.of(FROM, TO, opening("5000"), day(), NO_MANUAL);

        assertThat(ledger.rowsOldestFirst()).extracting(BankLedger.Row::balance)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(d("6000"), d("5600"), d("5850"), d("5950"), d("5900"));
        assertThat(ledger.rowsNewestFirst().getFirst().entry().providerTransactionId()).isEqualTo("S5");
        assertThat(ledger.rowsNewestFirst().getFirst().balance()).isEqualByComparingTo("5900");
        assertThat(ledger.in().amount()).isEqualByComparingTo("1350");
        assertThat(ledger.in().count()).isEqualTo(3);
        assertThat(ledger.out().amount()).isEqualByComparingTo("450");
        assertThat(ledger.out().count()).isEqualTo(2);
        assertThat(ledger.closing()).isEqualByComparingTo("5900");
    }

    @Test
    @DisplayName("every row under one match: matched, unmatched (both ways), ignored, refund matched")
    void byMatch() {
        BankLedger ledger = BankLedger.of(FROM, TO, opening("5000"), day(), NO_MANUAL);

        assertThat(ledger.byMatch().get(BankMatch.MATCHED).amount()).isEqualByComparingTo("1000");
        assertThat(ledger.byMatch().get(BankMatch.REFUND_MATCHED).amount()).isEqualByComparingTo("400");
        assertThat(ledger.byMatch().get(BankMatch.UNMATCHED).amount()).as("250 in + 50 out").isEqualByComparingTo("300");
        assertThat(ledger.byMatch().get(BankMatch.UNMATCHED).count()).isEqualTo(2);
        assertThat(ledger.byMatch().get(BankMatch.IGNORED).amount()).isEqualByComparingTo("100");
        assertThat(ledger.byMatch().values().stream().mapToLong(BankLedger.Total::count).sum()).isEqualTo(5);
    }

    @Test
    @DisplayName("check 1 shows the numbers; check 3 splits money in by match (money out is not in it); check 4 is passed on")
    void checks() {
        BankLedger.ManualReceipts manual = new BankLedger.ManualReceipts(2, d("3000000"));
        BankLedger.Checks checks = BankLedger.of(FROM, TO, opening("5000"), day(), manual).checks();

        assertThat(checks.balanceMoves().ok()).isTrue();
        assertThat(checks.balanceMoves().opening()).isEqualByComparingTo("5000");
        assertThat(checks.balanceMoves().in()).isEqualByComparingTo("1350");
        assertThat(checks.balanceMoves().out()).isEqualByComparingTo("450");
        assertThat(checks.balanceMoves().closing()).isEqualByComparingTo("5900");
        assertThat(checks.inByMatch().ok()).isTrue();
        assertThat(checks.inByMatch().in()).isEqualByComparingTo("1350");
        assertThat(checks.inByMatch().matched()).isEqualByComparingTo("1000");
        assertThat(checks.inByMatch().unmatched()).as("only the 250 that came in").isEqualByComparingTo("250");
        assertThat(checks.inByMatch().ignored()).isEqualByComparingTo("100");
        assertThat(checks.manualReceipts()).isSameAs(manual);
    }

    @Test
    @DisplayName("check 2 compares the closing balance with SePay's after the last transaction: equal ok, different not ok")
    void sepayBalanceCheck() {
        BankLedger.SepayBalance agree = BankLedger.of(FROM, TO, opening("5000"), day(), NO_MANUAL).checks()
                .sepayBalance();
        assertThat(agree.ok()).isTrue();
        assertThat(agree.closing()).isEqualByComparingTo("5900");
        assertThat(agree.sepay()).isEqualByComparingTo("5900");

        BankLedger.SepayBalance differ = BankLedger.of(FROM, TO, opening("5001"), day(), NO_MANUAL).checks()
                .sepayBalance();
        assertThat(differ.ok()).as("one dong off the bank's own balance").isFalse();
        assertThat(differ.closing()).isEqualByComparingTo("5901");
        assertThat(differ.sepay()).isEqualByComparingTo("5900");
    }

    @Test
    @DisplayName("SePay sent no balance with the last transaction, or the period has none: nothing to compare, ok is null")
    void noSepayBalance() {
        List<BankLedgerEntry> entries = List.of(
                entry(1, BankTransfer.Direction.IN, "1000", BankTransactionStatus.APPLIED, "6000"),
                entry(2, BankTransfer.Direction.OUT, "400", BankTransactionStatus.APPLIED, null));
        BankLedger.SepayBalance last = BankLedger.of(FROM, TO, opening("5000"), entries, NO_MANUAL).checks()
                .sepayBalance();
        assertThat(last.ok()).isNull();
        assertThat(last.sepay()).isNull();
        assertThat(last.closing()).isEqualByComparingTo("5600");

        assertThat(BankLedger.of(FROM, TO, opening("5000"), List.of(), NO_MANUAL).checks().sepayBalance().ok()).isNull();
    }

    @Test
    @DisplayName("an empty period: closing is the opening; totals are zero")
    void emptyPeriod() {
        BankLedger ledger = BankLedger.of(FROM, TO, opening("5000"), List.of(), NO_MANUAL);
        assertThat(ledger.closing()).isEqualByComparingTo("5000");
        assertThat(ledger.in().count()).isZero();
        assertThat(ledger.out().amount()).isEqualByComparingTo("0");
        assertThat(ledger.rowsNewestFirst()).isEmpty();
        assertThat(ledger.checks().balanceMoves().ok()).isTrue();
        assertThat(ledger.checks().inByMatch().ok()).isTrue();
    }

    @Test
    @DisplayName("no opening balance: no closing, no running balance, ok is null - but the rows and totals are all there")
    void noOpening() {
        BankLedger ledger = BankLedger.of(FROM, TO, null, day(), NO_MANUAL);

        assertThat(ledger.opening()).isNull();
        assertThat(ledger.closing()).isNull();
        assertThat(ledger.rowsOldestFirst()).hasSize(5).allSatisfy(row -> assertThat(row.balance()).isNull());
        assertThat(ledger.in().amount()).isEqualByComparingTo("1350");
        assertThat(ledger.out().amount()).isEqualByComparingTo("450");
        assertThat(ledger.checks().balanceMoves().ok()).isNull();
        assertThat(ledger.checks().balanceMoves().closing()).isNull();
        assertThat(ledger.checks().sepayBalance().ok()).isNull();
        assertThat(ledger.checks().sepayBalance().sepay()).as("SePay's balance is still shown").isEqualByComparingTo("5900");
        assertThat(ledger.checks().inByMatch().ok()).as("this check needs no opening").isTrue();
    }

    @Test
    @DisplayName("a balance that dips below zero is carried as it is")
    void negativeBalance() {
        BankLedger ledger = BankLedger.of(FROM, TO, opening("100"), List.of(
                entry(1, BankTransfer.Direction.OUT, "400", BankTransactionStatus.RECEIVED, null)), NO_MANUAL);
        assertThat(ledger.closing()).isEqualByComparingTo("-300");
    }
}
