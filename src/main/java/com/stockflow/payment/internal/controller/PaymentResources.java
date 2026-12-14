package com.stockflow.payment.internal.controller;

/**
 * Permission resource codes owned by the payment module. The money ledger's ({@code payment-receivables},
 * {@code payment-customer-transfers}, {@code payment-order-payments}, {@code payment-payments},
 * {@code payment-cod-remittances}, {@code payment-settlements}) went with it (4B-10 in the code, 4B-11 in the
 * database).
 */
final class PaymentResources {

    /** 4B-6: the installments of signed contracts - the accountant's, Sales' and (OWN) the customer's. */
    static final String INSTALLMENTS = "payment-installments";
    /** 4B-6: receipts the accountant records against installments from the bank statement, and voids. */
    static final String RECEIPTS = "payment-receipts";
    /** 4B-9: what cancellations and closures left to refund, and the accountant's records of the refunds made. */
    static final String REFUNDS = "payment-refunds";
    /**
     * QĐ-A (2026-11-26): credit requests - filed by the customer (OWN) and Sales, Sales' opinion, the accountant's
     * decision. Named for what is asked for, the customer's credit, though payment keeps them.
     */
    static final String CREDIT_REQUESTS = "customer-credit-requests";
    /** Part C (credit plan 2026-11-26): the transfers the bank feed reported, and the Accountant's queue of them. */
    static final String BANK_TRANSACTIONS = "payment-bank-transactions";

    /**
     * Owner decision 2026-12-05: the bank ledger, "Sổ dòng tiền" - the company account's movements, in and out, with a
     * running balance and the checks against the bank statement. VIEW_PAGE, READ, EXPORT, and UPDATE for typing the
     * balance at the start of a day.
     */
    static final String BANK_LEDGER = "payment-bank-ledger";

    /**
     * P8 (no permission of its own, owner decision impl-giao-p8): Sales record the customer's refund-or-credit choice and
     * a change of mind under the order module's permission for deciding on a delivery's aftermath - as carrying out a
     * shortfall card (P7b) - and the customer chooses refund or credit on the portal under {@link #SALES_ORDERS} UPDATE.
     */
    static final String SALES_ORDER_HOLDS = "sales-order-holds";
    static final String SALES_ORDERS = "sales-orders";

    private PaymentResources() {
    }
}
