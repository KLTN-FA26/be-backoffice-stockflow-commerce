package com.stockflow.payment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.payment.internal.domain.BankLedger;
import com.stockflow.payment.internal.domain.BankLedgerEntry;
import com.stockflow.payment.internal.domain.BankLedgerReads;
import com.stockflow.payment.internal.domain.BankOpeningBalance;
import com.stockflow.payment.internal.domain.BankOpeningBalances;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05; docs 15 changed to allow it): what the company's bank
 * account did over a period, read from the transactions SePay reported - money in and money out - never from the
 * receipts. It starts from the balance the Accountant typed from the bank statement ({@link BankOpeningBalance}), adds the
 * bank's movements and shows the balance after each, and checks the result four ways ({@link BankLedger}).
 *
 * <p><b>Read in one snapshot</b> ({@code REPEATABLE_READ}): the opening, the rows and the manual receipts are several
 * statements, and a transaction kept between two of them would otherwise be in a total and not in the rows.</p>
 *
 * <p>The account is the one customers are told to pay into ({@link BankFeedProperties#accountNumber}, which follows the
 * company bank account when not set apart). Rule L5: its transactions, and those SePay named no account for. With no account
 * configured every account's transactions are read, and no opening balance can be typed.</p>
 */
@Service
@Transactional(readOnly = true)
public class BankLedgerService {

    private static final Logger log = LoggerFactory.getLogger(BankLedgerService.class);

    /** The longest period: a year and a day, as every finance screen. */
    public static final int MAX_DAYS = 366;
    /** The most transactions one period lists; a longer one is refused rather than cut, which would misstate the balance. */
    public static final int MAX_ROWS = 5_000;

    /** The company account the ledger is of; either part is null when not configured. */
    public record Account(String accountNumber, String bankName) {
    }

    /** A ledger and the account it is of. */
    public record LedgerView(Account account, BankLedger ledger) {
    }

    /** A page of receipts recorded by hand. */
    public record ManualReceipts(List<BankLedgerReads.ManualReceipt> rows, long total, int page, int size) {
    }

    private final BankLedgerReads reads;
    private final BankOpeningBalances openings;
    private final BankFeedProperties feed;
    private final CompanyBankProperties company;
    private final Clock clock;

    BankLedgerService(BankLedgerReads reads, BankOpeningBalances openings, BankFeedProperties feed,
                      CompanyBankProperties company, Clock clock) {
        this.reads = reads;
        this.openings = openings;
        this.feed = feed;
        this.company = company;
        this.clock = clock;
    }

    /** The company account, as configured. */
    public Account account() {
        String number = digits(feed.accountNumber());
        if (number == null) {
            number = digits(company.accountNumber());
        }
        String bank = company.bankName() == null || company.bankName().isBlank() ? null : company.bankName().strip();
        return new Account(number, bank);
    }

    /**
     * The ledger of {@code from} to {@code to}, both days included (Asia/Ho_Chi_Minh).
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a missing end, an end before the start, a period longer
     *                           than {@value #MAX_DAYS} days, or one with more than {@value #MAX_ROWS} transactions
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerView ledger(LocalDate from, LocalDate to) {
        period(from, to);
        Account account = account();
        List<BankLedgerEntry> entries = reads.entries(account.accountNumber(), start(from), start(to.plusDays(1)),
                MAX_ROWS + 1);
        if (entries.size() > MAX_ROWS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A period lists at most %d bank transactions: choose a shorter one".formatted(MAX_ROWS))
                    .localized("refusal.payment.bankLedgerTooManyRows", MAX_ROWS);
        }
        BankLedger ledger = BankLedger.of(from, to, opening(account, from), entries, reads.manualReceipts(from, to));
        return new LedgerView(account, ledger);
    }

    /**
     * The balance at the start of {@code from} (rule L3): the latest figure typed on or before that day, moved forward by
     * the bank's own movements since the figure's day began; null when none was typed.
     */
    private BankOpeningBalance.Opening opening(Account account, LocalDate from) {
        if (account.accountNumber() == null) {
            return null;
        }
        BankOpeningBalance entered = openings.latestOnOrBefore(account.accountNumber(), from).orElse(null);
        if (entered == null) {
            return null;
        }
        BankLedgerReads.Flows since = reads.flows(account.accountNumber(), start(entered.balanceOn()), start(from));
        return BankOpeningBalance.opening(entered, from, since.in(), since.out(),
                reads.sepayBalanceBefore(account.accountNumber(), start(from)));
    }

    /**
     * The receipts RECORDED with a received day in the period and no bank transaction behind them - check 4 of the ledger,
     * from the very predicate its count and sum use.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ManualReceipts manualReceipts(LocalDate from, LocalDate to, int page, int size) {
        period(from, to);
        int pageNumber = Math.max(page, 0);
        int pageSize = Math.min(size < 1 ? Pages.DEFAULT_PAGE_SIZE : size, Pages.MAX_PAGE_SIZE);
        BankLedgerReads.ManualReceiptPage found = reads.manualReceiptPage(from, to, pageNumber, pageSize);
        return new ManualReceipts(found.rows(), found.total(), pageNumber, pageSize);
    }

    /** Every figure the Accountant typed for the company account, the latest day first. */
    public List<BankOpeningBalance> openings() {
        Account account = account();
        return account.accountNumber() == null ? List.of() : openings.history(account.accountNumber());
    }

    /**
     * The Accountant types the balance at the start of {@code day}, from the bank statement; typing a day again replaces
     * the figure, who and when (rule L3).
     *
     * @param version null for a day nobody typed yet, else the version of the entry the Accountant saw
     * @throws BusinessException {@code BANK_LEDGER_ACCOUNT_NOT_CONFIGURED}; {@code OPTIMISTIC_LOCK} (409) for a version that
     *                           is not the entry's now; {@code VALIDATION_FAILED} for a day after today, a balance that
     *                           is not whole dong or a note over {@value BankOpeningBalance#NOTE_MAX} characters
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "bank-opening-balance", resourceId = "#result?.id()",
            details = "{balanceOn: #day}")
    public BankOpeningBalance enterOpening(LocalDate day, BigDecimal balance, String note, Long version, UUID by) {
        String account = account().accountNumber();
        if (account == null) {
            throw new BusinessException(ErrorCode.BANK_LEDGER_ACCOUNT_NOT_CONFIGURED,
                    "No company bank account is configured")
                    .localized("refusal.payment.bankLedgerAccountNotConfigured");
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, BusinessCalendar.ZONE);
        BankOpeningBalance existing = openings.lock(account, day).orElse(null);
        BankOpeningBalance saved;
        if (existing == null) {
            if (version != null) {
                throw changed(day);
            }
            saved = openings.save(BankOpeningBalance.enter(account, day, balance, note, by, now, today));
        } else {
            if (version == null || version != existing.version()) {
                throw changed(day);
            }
            existing.replace(balance, note, by, now, today);
            saved = openings.save(existing);
        }
        log.info("Bank opening balance of {} entered by {}", day, by);
        return saved;
    }

    private static BusinessException changed(LocalDate day) {
        return new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                "The opening balance of %s changed since it was read".formatted(day));
    }

    /** The first instant of a business day. */
    static Instant start(LocalDate day) {
        return day.atStartOfDay(BusinessCalendar.ZONE).toInstant();
    }

    /** A period is from - to, both days included, at most {@value #MAX_DAYS} days. */
    static void period(LocalDate from, LocalDate to) {
        List<FieldError> errors = new ArrayList<>();
        if (from == null) {
            errors.add(FieldError.of("from", "required"));
        }
        if (to == null) {
            errors.add(FieldError.of("to", "required"));
        }
        if (errors.isEmpty() && to.isBefore(from)) {
            errors.add(FieldError.of("to", "must not be before from"));
        }
        if (errors.isEmpty() && ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            errors.add(FieldError.of("to", "at most " + MAX_DAYS + " days from from"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A period is from - to, at most " + MAX_DAYS
                    + " days", errors);
        }
    }

    private static String digits(String account) {
        String stripped = account == null ? "" : account.replaceAll("\\s", "");
        return stripped.isEmpty() ? null : stripped;
    }
}
