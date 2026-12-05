package com.stockflow.payment.internal.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** The balances the Accountant typed for the company bank account ({@code payment.bank_opening_balance}). */
public interface BankOpeningBalances {

    /** The entry for exactly this day, if one was typed. */
    Optional<BankOpeningBalance> find(String accountNumber, LocalDate day);

    /** The entry for exactly this day, locked ({@code SELECT ... FOR UPDATE}). */
    Optional<BankOpeningBalance> lock(String accountNumber, LocalDate day);

    /** The latest entry dated on or before {@code day}: where a ledger starting that day begins. */
    Optional<BankOpeningBalance> latestOnOrBefore(String accountNumber, LocalDate day);

    /** Every entry of the account, the latest day first. */
    List<BankOpeningBalance> history(String accountNumber);

    /**
     * Writes a new entry, or the replacement of one read through {@link #lock}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when another entry for the same day
     *         was written meanwhile ({@code uk_bank_opening_balance_day}) or the entry changed since it was read
     */
    BankOpeningBalance save(BankOpeningBalance balance);
}
