package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Bank ledger rule L3: where a period's balance starts, from the figure the Accountant typed. */
class BankOpeningBalanceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 5);
    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    private static final UUID HONG = Identifiers.newId();
    private static final UUID LAN = Identifiers.newId();
    private static final String ACCOUNT = "0071001234567";

    private static BankOpeningBalance typed(LocalDate day, String balance) {
        return BankOpeningBalance.enter(ACCOUNT, day, new BigDecimal(balance), "Bank statement", HONG, NOW, TODAY);
    }

    private static BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    @Test
    @DisplayName("typed for the period's first day: that figure, ENTERED, nothing added")
    void typedForTheFirstDay() {
        BankOpeningBalance.Opening opening = BankOpeningBalance.opening(typed(LocalDate.of(2026, 12, 1),
                "1204500000"), LocalDate.of(2026, 12, 1), money("999"), money("1"), money("1204500000"));
        assertThat(opening.balance()).isEqualByComparingTo("1204500000");
        assertThat(opening.source()).isEqualTo(BankOpeningBalance.Source.ENTERED);
        assertThat(opening.enteredOn()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(opening.enteredBy()).isEqualTo(HONG);
        assertThat(opening.note()).isEqualTo("Bank statement");
        assertThat(opening.sepayBalance()).isEqualByComparingTo("1204500000");
    }

    @Test
    @DisplayName("typed for an earlier day: derived - plus what came in, less what went out, since that day began")
    void derivedFromAnEarlierDay() {
        BankOpeningBalance.Opening opening = BankOpeningBalance.opening(typed(LocalDate.of(2026, 12, 1), "1000000000"),
                LocalDate.of(2026, 12, 4), money("250000000"), money("80000000"), null);
        assertThat(opening.balance()).isEqualByComparingTo("1170000000");
        assertThat(opening.source()).isEqualTo(BankOpeningBalance.Source.DERIVED);
        assertThat(opening.enteredOn()).as("the entry it stands on").isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(opening.sepayBalance()).isNull();
    }

    @Test
    @DisplayName("nothing typed on or before the first day: no opening at all")
    void nothingTyped() {
        assertThat(BankOpeningBalance.opening(null, LocalDate.of(2026, 12, 4), BigDecimal.ZERO, BigDecimal.ZERO, null))
                .isNull();
    }

    @Test
    @DisplayName("typing a day again replaces the figure, the note, who and when; the day stays")
    void typedAgain() {
        BankOpeningBalance entry = typed(LocalDate.of(2026, 12, 1), "1000");
        entry.replace(money("2000"), "  corrected ", LAN, NOW.plusSeconds(60), TODAY);
        assertThat(entry.balance()).isEqualByComparingTo("2000");
        assertThat(entry.note()).isEqualTo("corrected");
        assertThat(entry.enteredBy()).isEqualTo(LAN);
        assertThat(entry.enteredAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(entry.balanceOn()).isEqualTo(LocalDate.of(2026, 12, 1));
    }

    @Test
    @DisplayName("a balance is whole dong (an overdraft may be negative); the day is not after today; the note is short")
    void validation() {
        assertThat(typed(LocalDate.of(2026, 12, 1), "-5000").balance()).isEqualByComparingTo("-5000");
        assertThat(typed(LocalDate.of(2026, 12, 1), "5000.00").balance()).isEqualByComparingTo("5000");
        assertThatThrownBy(() -> typed(LocalDate.of(2026, 12, 1), "5000.5"))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> typed(TODAY.plusDays(1), "5000"))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> BankOpeningBalance.enter(ACCOUNT, TODAY, money("1"), "x".repeat(501), HONG, NOW, TODAY))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThat(BankOpeningBalance.enter(ACCOUNT, TODAY, money("1"), "   ", HONG, NOW, TODAY).note())
                .as("a blank note is none").isNull();
    }
}
