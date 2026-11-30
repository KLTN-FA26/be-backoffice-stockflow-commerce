package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.domain.ReceiptFilter;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Paged lists of installments and receipts for the accountant, Sales and the customer (4B-6). */
public interface InstallmentSearch {

    /**
     * Every filter null means "any". {@code dueBefore} keeps installments due before that day; {@code reached} true keeps
     * those whose milestone came (what is due), false those still waiting for it. {@code overdue} with the day it is
     * asked on ({@code overdueOn}) keeps the installments overdue that day - past their due day and still owing - or,
     * false, those that are not: what the aged-receivables reading filters by, since overdue is no status
     * (WF-05 fix plan, section 8). {@code dueFrom} keeps installments due on or after that day (the overdue scan reads
     * the ones that turned overdue lately).
     *
     * <p>{@code customerIds} keeps the installments of those customers: null is any customer, empty is none - what a
     * search for customers that matched nobody must answer, never every row. {@code owing} true keeps what is due and
     * still owed (the receivables screen, FE BE-5): the milestone came ({@code reached_at} set) and it is DUE or
     * PARTIALLY_PAID - fee items included, which are reached the moment they are opened; overdue ones included, since
     * overdue is a flag on those two statuses, not a third. NOT_DUE never has a milestone that came
     * ({@code ck_installment_status_facts}), and one paid early before its milestone is not due yet. False or null is
     * no filter.</p>
     *
     * <p>{@code unannounced} true keeps the installments whose overdue was not announced for their current due date
     * (WF-05 BE-49: {@code overdue_announced_for} is not {@code due_date}) - the overdue scan's reading.</p>
     *
     * <p>{@code search}, the term the accountant typed (audit bo-27), widens {@code customerIds}: an installment of one
     * of those customers, or one whose contract number or order number contains the term (case aside), is kept. The
     * customers matching the term are read through {@code customer :: api} before (this schema is not JOINed,
     * ADR-0007), so the number half is what this query adds. With no {@code customerIds} the term alone filters; null
     * or blank is no search.</p>
     *
     * <p>{@code outstanding} keeps the installments that still owe exactly that amount (audit bo-26: the installments
     * a bank transfer of that amount could pay) - what {@link Installment#outstanding} answers and the list shows: the
     * amount less what was paid and taken off, zero once cancelled. Compared as numbers, so {@code 660000} matches
     * {@code 660000.0000}.</p>
     *
     * <p>{@code responsibleTo} keeps the installments of those customers only, whatever the search found (role screens
     * Q-9: the customers the caller owns or covers today, read through {@code customer :: api}): null is any customer.
     * Never empty - a caller who answers for no customer is answered without a read, and an empty set is refused here.
     * Unlike {@code customerIds} it is never widened by the number search - it narrows the list the
     * other filters make.</p>
     *
     * <p>{@code notOfBatches} leaves out the installments tied to those delivery batches (null or empty: none left
     * out) - the batches closed with nothing delivered, when the list is "delivered, not collected" (BE-2 review,
     * business m3). An installment tied to no batch is never left out.</p>
     */
    record InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status, InstallmentMilestone milestone,
                             LocalDate dueBefore, Boolean reached, Boolean overdue, LocalDate overdueOn,
                             LocalDate dueFrom, java.util.Collection<UUID> customerIds, Boolean owing,
                             Boolean unannounced, String search, BigDecimal outstanding,
                             java.util.Collection<UUID> responsibleTo, java.util.Collection<UUID> notOfBatches) {

        public InstallmentFilter {
            notOfBatches = notOfBatches == null || notOfBatches.isEmpty() ? null : java.util.List.copyOf(notOfBatches);
            overdueOn = overdue == null ? null : java.util.Objects.requireNonNull(overdueOn, "overdueOn");
            customerIds = customerIds == null ? null : java.util.List.copyOf(customerIds);
            search = search == null || search.isBlank() ? null : search.strip();
            if (responsibleTo != null && responsibleTo.isEmpty()) {
                throw new IllegalArgumentException(
                        "No customer to list: a caller who answers for none is answered without a read");
            }
            responsibleTo = responsibleTo == null ? null : java.util.List.copyOf(responsibleTo);
        }

        /** The same filter leaving out the installments tied to {@code batches} instead (null or empty: none). */
        public InstallmentFilter leavingOut(java.util.Collection<UUID> batches) {
            return new InstallmentFilter(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn,
                    dueFrom, customerIds, owing, unannounced, search, outstanding, responsibleTo, batches);
        }

        /** Leaving out no delivery batch. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn, LocalDate dueFrom,
                                 java.util.Collection<UUID> customerIds, Boolean owing, Boolean unannounced,
                                 String search, BigDecimal outstanding, java.util.Collection<UUID> responsibleTo) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, dueFrom, customerIds,
                    owing, unannounced, search, outstanding, responsibleTo, null);
        }

        /** Without the caller's own customers. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn, LocalDate dueFrom,
                                 java.util.Collection<UUID> customerIds, Boolean owing, Boolean unannounced,
                                 String search, BigDecimal outstanding) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, dueFrom, customerIds,
                    owing, unannounced, search, outstanding, null);
        }

        /** Without the accountant's number search or the outstanding amount. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn, LocalDate dueFrom,
                                 java.util.Collection<UUID> customerIds, Boolean owing, Boolean unannounced) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, dueFrom, customerIds,
                    owing, unannounced, null, null);
        }

        /** Without the overdue scan's reading. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn, LocalDate dueFrom,
                                 java.util.Collection<UUID> customerIds, Boolean owing) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, dueFrom, customerIds,
                    owing, null);
        }

        /** Without a customer search or the owing reading. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn, LocalDate dueFrom) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, dueFrom, null, null,
                    null);
        }

        /** Without a lower bound on the due day. */
        public InstallmentFilter(UUID customerId, UUID orderId, InstallmentStatus status,
                                 InstallmentMilestone milestone, LocalDate dueBefore, Boolean reached,
                                 Boolean overdue, LocalDate overdueOn) {
            this(customerId, orderId, status, milestone, dueBefore, reached, overdue, overdueOn, null);
        }
    }

    Page<Installment> installments(InstallmentFilter filter, Pageable pageable);

    /**
     * The delivery batches the installments {@code filter} keeps are tied to, ignoring its {@code notOfBatches}: the
     * only batches whose state can change what that list shows - those the order module is asked about when the list is
     * "delivered, not collected" (BE-2 re-review N-1: never every owing batch of the book, whatever the list's
     * customer, search or "mine").
     */
    java.util.Set<UUID> batchesOf(InstallmentFilter filter);

    /**
     * Every filter null means "any"; {@code reference} matches the statement reference as BR-03 compares it - case and
     * whitespace aside ({@code PaymentReceipt.normalize}); the days bound {@code received_on}, both inclusive.
     */
    Page<PaymentReceipt> receipts(ReceiptFilter filter, Pageable pageable);

    /**
     * What the RECORDED receipts among those {@code filter} matches add up to, one total per currency (none when
     * nothing matched): the figure above the accountant's list (2026-11-14 plan, BE2-A). A voided receipt counts no
     * money (15 §5.3), so it is left out even when the filter asks for VOIDED ones.
     */
    List<ReceiptTotal> recordedTotals(ReceiptFilter filter);

    /** How many RECORDED receipts in one currency, and their sum. */
    record ReceiptTotal(String currency, long count, BigDecimal amount) {
    }
}
