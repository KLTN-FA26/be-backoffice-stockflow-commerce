package com.stockflow.payment.api;

import com.stockflow.common.api.PageResponse;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The payment module's figures for the accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính":
 * Việc của bạn, Tổng quan tài chính, Công nợ một khách, Thanh toán theo hợp đồng): what is owed, overdue, due soon,
 * collected and waiting in the bank feed, each figure with the rows that make it up.
 *
 * <p><b>One predicate per figure.</b> Every {@link InstallmentSet} is one SQL condition over
 * {@code payment.installment}, used both for its total ({@link #totals}) and for its rows ({@link #items}), so the list a
 * tile opens always adds up to the tile. The receivable sets are the receivables report's ({@link Receivables}): the
 * same milestones, the same ages against the same day, so a bucket here never disagrees with the report.</p>
 *
 * <p><b>Today only</b>, like {@link Receivables}: the module keeps what each installment still owes, not a ledger of
 * payments (kltn-docs 15 §4.7 step 21), so every installment figure is as of {@code today}, the Asia/Ho_Chi_Minh
 * business day the caller passes. Only receipts are read over a period, by the day the money was received.</p>
 *
 * <p>VND only (kltn-docs 17 §4.11 step 45: the reports read VND orders).</p>
 */
public interface FinanceFigures {

    /** How many days ahead "due soon" looks (the mock's "Đến hạn 7 ngày tới"). */
    int DUE_SOON_DAYS = 7;

    /** How many days ahead "expected to collect" looks (owner decision 2026-12-05, option A: "Dự kiến thu 30 ngày"). */
    int EXPECTED_DAYS = 30;

    /**
     * The sets of open installments (and fee items) a figure is made of. "Open" is not PAID and not CANCELLED with
     * something still owed (amount less paid less reduced).
     */
    enum InstallmentSet {
        /** "Phải thu còn lại": every open installment and fee item, whatever its milestone. */
        OPEN,
        /** Every open one past its due day (15 §4.1 step 4), the ones due on signing included. */
        OVERDUE,
        /**
         * Due from today to {@link #DUE_SOON_DAYS} days ahead, plus the installments before delivery whose milestone came
         * and that still owe: they have no due day but block the handover now (15 §4.1 step 2).
         */
        DUE_SOON,
        /** Receivable (15 §4.3 step 8) and past its due day: "Tổng quá hạn" of 15 §4.7; never one due on signing. */
        OVERDUE_RECEIVABLE,
        /** Receivable, due today or later. */
        NOT_YET_DUE,
        /** Receivable, 1 to 30 days past its due day. */
        OVERDUE_1_30,
        /** Receivable, 31 to 60 days past its due day. */
        OVERDUE_31_60,
        /** Receivable, 61 to 90 days past its due day. */
        OVERDUE_61_90,
        /** Receivable, more than 90 days past its due day. */
        OVERDUE_OVER_90,
        /**
         * "Dự kiến thu 30 ngày" (owner decision 2026-12-05, option A): {@link #DUE_SOON}'s condition over
         * {@link #EXPECTED_DAYS} days instead of {@link #DUE_SOON_DAYS} - due from today to 30 days ahead, plus the
         * installments before delivery whose milestone came. Every row of DUE_SOON is one of these.
         */
        DUE_30,
        /**
         * "x đến hạn (y quá hạn)" (owner decision 2026-12-05, option A): {@link #OVERDUE} or {@link #DUE_SOON}, one row
         * once. Its count is x; {@code OVERDUE}'s count is y, which never exceeds x because every OVERDUE row is one of
         * these.
         */
        DUE_OR_OVERDUE
    }

    /**
     * @param amount    what the rows still owe
     * @param items     how many rows
     * @param customers how many customers they are of
     */
    record ItemTotals(BigDecimal amount, long items, long customers) {
    }

    /**
     * One open installment or fee item.
     *
     * @param daysOverdue    whole days past the due day, 0 when not overdue or without a due day
     * @param blocksHandover an installment before delivery whose milestone came and that still owes (15 §4.1 step 2)
     * @param lastModifiedAt when the row last changed (its creation when never)
     */
    record OpenItem(UUID id, UUID customerId, UUID contractId, String contractNumber, UUID orderId, String orderNumber,
                    String name, String milestone, String status, BigDecimal amount, BigDecimal outstanding,
                    LocalDate dueDate, int daysOverdue, boolean blocksHandover, Instant lastModifiedAt) {
    }

    /** A page of open items and the totals of every row of the filter. */
    record OpenItems(PageResponse<OpenItem> rows, ItemTotals totals) {
    }

    /** A sum of money and how many records make it. */
    record MoneyCount(BigDecimal amount, long count) {
    }

    /** What was received on one day: the RECORDED receipts with that received day. */
    record DayTotal(LocalDate day, BigDecimal amount, long count) {
    }

    /**
     * Where one contract's money stands today, over its payment plan (the installments on signing, before and after
     * delivery; fee items are not the contract's value).
     *
     * @param value    the plan's amounts added up: the contract's total with tax as signed
     * @param paid     what was paid on them
     * @param owed     what the open ones still owe
     * @param overdue  the part of {@code owed} past its due day
     * @param reduced  what neither was paid nor is owed: taken off by a closure or a return, or cancelled
     */
    record ContractStanding(UUID contractId, BigDecimal value, BigDecimal paid, BigDecimal owed, BigDecimal overdue,
                            BigDecimal reduced) {

        /** What is owed and not overdue yet. */
        public BigDecimal notYetDue() {
            return owed.subtract(overdue);
        }
    }

    /**
     * The total of one set as of {@code today}.
     *
     * @param customerIdOrNull one customer, or null for all
     */
    ItemTotals totals(InstallmentSet set, LocalDate today, UUID customerIdOrNull);

    /**
     * The rows of one set as of {@code today}, with the totals of every row the filter keeps.
     *
     * @param sort {@code lastModifiedAt} (the default, newest first), {@code dueDate}, {@code outstanding} or
     *             {@code daysOverdue}, with {@code ,asc} or {@code ,desc}
     * @throws com.stockflow.common.error.BusinessException 400 for a sort outside the list or a bad page
     */
    OpenItems items(InstallmentSet set, LocalDate today, UUID customerIdOrNull, UUID contractIdOrNull, int page,
                    int size, String sort);

    /**
     * The bank feed's incoming transfers waiting for the accountant or not processed yet (RECEIVED, NEEDS_REVIEW). Money
     * going out is never in it: an outgoing transfer waits for a refund, not for an installment (bank ledger, rule L2).
     */
    MoneyCount unmatchedTransfers();

    /**
     * The RECORDED receipts received each day from {@code from} to {@code to}, both inclusive; a day with none is
     * absent.
     */
    List<DayTotal> receivedByDay(LocalDate from, LocalDate to, UUID customerIdOrNull);

    /**
     * What became owed in the period, the flow into {@link InstallmentSet#OPEN}: every installment and fee item (VND)
     * created on an Asia/Ho_Chi_Minh day from {@code from} to {@code to}, both inclusive, at its full amount, whatever
     * became of it since - paid, reduced or cancelled money still was owed. An installment is created when its contract
     * is signed, a fee item when it is charged. The denominator of DSO (owner decision 2026-12-05, option A).
     */
    MoneyCount raised(LocalDate from, LocalDate to);

    /** Where these contracts' money stands as of {@code today}; a contract without installments is absent. */
    List<ContractStanding> contracts(Collection<UUID> contractIds, LocalDate today);
}
