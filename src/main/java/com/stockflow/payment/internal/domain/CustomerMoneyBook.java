package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port of what the system owes customers (P8; kltn-docs 15 §4.5, §5.2, §5.6, BR-36, BR-37): the sums
 * payable on their orders, the credits they kept, and the installment reductions a reduction ("bớt") made. One port:
 * they move together - a reduction's excess is a payable, a payable kept is a credit - and
 * {@code payment.assert_order_refund} holds them to the refund records at commit.
 *
 * <p>Locks: the order first ({@code InstallmentOrders.lockForPayment}), then the installments, then these rows.</p>
 */
public interface CustomerMoneyBook {

    /** An order's money owed to its customer: payable in force, refunded by live records, kept as credit (§5.2). */
    record RefundFigures(BigDecimal payable, BigDecimal refunded, BigDecimal credited) {

        public static final RefundFigures NONE = new RefundFigures(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        /** "Còn phải hoàn": payable less refunded less credited, never below zero. */
        public BigDecimal remaining() {
            return payable.subtract(refunded).subtract(credited).max(BigDecimal.ZERO);
        }
    }

    /** One offset receipt that used a credit, for the credit's detail. */
    record CreditUse(UUID receiptId, String receiptStatus, UUID installmentId, UUID orderId, String orderNumber,
                     String contractNumber, int installmentSeq, String installmentName, BigDecimal amount,
                     Instant recordedAt, Instant voidedAt) {
    }

    /** A customer's credits left (15 §4.5 step 16a: "khoản trừ còn lại" on the customer's profile). */
    record CreditSummary(UUID customerId, int openCount, BigDecimal remaining) {
    }

    // ---- payables ---------------------------------------------------------------------------------------------------

    void insert(CustomerPayable payable);

    /** Writes the choice or the re-label of a payable read through {@link #lockPayable}. */
    void update(CustomerPayable payable);

    Optional<CustomerPayable> findPayable(UUID id);

    /** The payable, its row locked until the transaction ends. */
    Optional<CustomerPayable> lockPayable(UUID id);

    /** The order's payables, oldest first, cancelled ones included. */
    List<CustomerPayable> payablesOf(UUID orderId);

    /** These payables, in one read; an id with none is left out. */
    List<CustomerPayable> payables(Collection<UUID> ids);

    Optional<CustomerPayable> payableOfSettlement(UUID settlementId);

    // ---- credits ----------------------------------------------------------------------------------------------------

    /** The next credit's code, {@code KT-000001} and on, from a sequence (gaps accepted). */
    String nextCreditCode();

    void insert(CustomerCredit credit);

    /** Writes what moved on a credit read through {@link #lockCredit}. */
    void update(CustomerCredit credit);

    Optional<CustomerCredit> findCredit(UUID id);

    Optional<CustomerCredit> lockCredit(UUID id);

    /** The credits kept from the order's payables, oldest first. */
    List<CustomerCredit> creditsOfOrder(UUID sourceOrderId);

    /** The offset receipts that used the credit, oldest first, voided ones included. */
    List<CreditUse> usesOf(UUID creditId);

    CreditSummary summaryOf(UUID customerId);

    /** What is left of each customer's OPEN credits, for the receivables report; a customer with none is absent. */
    Map<UUID, BigDecimal> remainingByCustomer(Collection<UUID> customerIds);

    // ---- reductions -------------------------------------------------------------------------------------------------

    /** Writes what reduction {@code reductionId} took off one installment (the installment saved before). */
    void insertReduction(UUID reductionId, UUID installmentId, BigDecimal amount);

    /** Whether the money of reduction {@code reductionId} was settled already (a row or a payable): replays do nothing. */
    boolean reductionSettled(UUID reductionId);

    // ---- figures ----------------------------------------------------------------------------------------------------

    RefundFigures figuresOf(UUID orderId);

    /** {@link #figuresOf(UUID)} of several orders in one read; an order with nothing payable is absent. */
    Map<UUID, RefundFigures> figuresOf(Collection<UUID> orderIds);
}
