package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * The balance of the company bank account at the START of a day, typed by the Accountant from the bank statement (owner
 * decision 2026-12-05, rule L3). The system keeps no money books (15 BR-06); this one figure is the starting point that
 * turns the bank's movements into balances. One per (account, day): typing the day again {@link #replace replaces} it,
 * the version making sure the Accountant replaced the figure they saw.
 */
public final class BankOpeningBalance {

    public static final int NOTE_MAX = 500;

    private final UUID id;
    private final String accountNumber;
    private final LocalDate balanceOn;
    private BigDecimal balance;
    private String note;
    private UUID enteredBy;
    private Instant enteredAt;
    private final long version;

    /** Restores one as stored. */
    public BankOpeningBalance(UUID id, String accountNumber, LocalDate balanceOn, BigDecimal balance, String note,
                              UUID enteredBy, Instant enteredAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.accountNumber = Objects.requireNonNull(accountNumber, "accountNumber");
        this.balanceOn = Objects.requireNonNull(balanceOn, "balanceOn");
        this.balance = Objects.requireNonNull(balance, "balance");
        this.note = note;
        this.enteredBy = Objects.requireNonNull(enteredBy, "enteredBy");
        this.enteredAt = Objects.requireNonNull(enteredAt, "enteredAt");
        this.version = version;
    }

    /**
     * A figure typed for a day.
     *
     * @param today the business day now: the balance at the start of a day that has not begun is nobody's figure
     * @throws BusinessException {@code VALIDATION_FAILED} for a day after today, a balance that is not whole dong, or a
     *                           note longer than {@value #NOTE_MAX}
     */
    public static BankOpeningBalance enter(String accountNumber, LocalDate day, BigDecimal balance, String note,
                                           UUID by, Instant at, LocalDate today) {
        validate(day, balance, note, today);
        return new BankOpeningBalance(Identifiers.newId(), accountNumber, day, whole(balance), clean(note), by, at, 0L);
    }

    /** The same day typed again: the figure, the note, who and when are the new ones. */
    public void replace(BigDecimal newBalance, String newNote, UUID by, Instant at, LocalDate today) {
        validate(balanceOn, newBalance, newNote, today);
        this.balance = whole(newBalance);
        this.note = clean(newNote);
        this.enteredBy = Objects.requireNonNull(by, "by");
        this.enteredAt = Objects.requireNonNull(at, "at");
    }

    private static void validate(LocalDate day, BigDecimal balance, String note, LocalDate today) {
        if (day == null || day.isAfter(today)) {
            throw invalid("The day of an opening balance is not after today", "refusal.payment.bankOpeningDay");
        }
        if (balance == null || balance.stripTrailingZeros().scale() > 0
                || balance.abs().compareTo(new BigDecimal("1E15")) >= 0) {
            throw invalid("An opening balance is a whole number of dong", "refusal.payment.bankOpeningBalance");
        }
        if (note != null && note.strip().length() > NOTE_MAX) {
            throw invalid("The note is at most %d characters".formatted(NOTE_MAX), "refusal.payment.bankOpeningNote",
                    NOTE_MAX);
        }
    }

    private static BigDecimal whole(BigDecimal balance) {
        return balance.setScale(0);
    }

    private static String clean(String note) {
        return note == null || note.isBlank() ? null : note.strip();
    }

    private static BusinessException invalid(String message, String key, Object... arguments) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message).localized(key, arguments);
    }

    /**
     * Where a ledger starts (rule L3): the latest figure typed on or before the period's first day, moved forward by the
     * bank's own movements since that figure's day began.
     *
     * @param entered   the latest entry dated on or before {@code from}; null when none was typed
     * @param from      the period's first day
     * @param inSince   what came in from the start of {@code entered}'s day up to the start of {@code from}
     * @param outSince  what went out in the same time
     * @param sepayBalance SePay's balance after the last transaction before {@code from}; null when there is none or
     *                  SePay sent none
     * @return null when no figure was typed on or before {@code from}: the ledger cannot say where it starts
     */
    public static Opening opening(BankOpeningBalance entered, LocalDate from, BigDecimal inSince, BigDecimal outSince,
                                  BigDecimal sepayBalance) {
        if (entered == null) {
            return null;
        }
        boolean typedForTheDay = entered.balanceOn.equals(from);
        BigDecimal derived = typedForTheDay ? entered.balance : entered.balance.add(inSince).subtract(outSince);
        return new Opening(derived, typedForTheDay ? Source.ENTERED : Source.DERIVED, entered.balanceOn, entered.enteredBy,
                entered.enteredAt, entered.note, sepayBalance);
    }

    /** Whether the opening is the figure typed for the very first day of the period, or worked out from an earlier one. */
    public enum Source { ENTERED, DERIVED }

    /**
     * The balance at the start of a period and where it came from.
     *
     * @param enteredOn the day of the entry it stands on (the period's first day when {@code source} is ENTERED)
     * @param sepayBalance SePay's own balance at that moment, to compare with; null when unknown
     */
    public record Opening(BigDecimal balance, Source source, LocalDate enteredOn, UUID enteredBy, Instant enteredAt,
                          String note, BigDecimal sepayBalance) {
    }

    public UUID id() { return id; }
    public String accountNumber() { return accountNumber; }
    public LocalDate balanceOn() { return balanceOn; }
    public BigDecimal balance() { return balance; }
    public String note() { return note; }
    public UUID enteredBy() { return enteredBy; }
    public Instant enteredAt() { return enteredAt; }
    public long version() { return version; }
}
