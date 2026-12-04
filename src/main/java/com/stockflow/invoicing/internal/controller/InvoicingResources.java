package com.stockflow.invoicing.internal.controller;

/** Permission resource codes owned by the invoicing module (V20261120000300). */
final class InvoicingResources {

    /**
     * E-invoices: READ for the accountant, the Sales Manager, Sales and the administrator - Sales only for the customers
     * they act for, the others for every customer through {@link #EINVOICES_ALL_CUSTOMERS} (V20270130000100, QUYET-DINH
     * F5); CREATE (draw a draft up from a delivered shipment), UPDATE (correct, void or reopen a draft), APPROVE (issue,
     * and ask the provider again) and EXPORT (the period register) for the accountant. READ also for the customer, for
     * its own issued invoices on the portal (V20261120000600): the back-office handlers refuse a portal account.
     */
    static final String EINVOICES = "einvoices";
    /**
     * The customer module's legal profiles (V20261120000100). It guarded "send the invoice e-mail again" while its
     * holders were exactly those told of a missing invoice e-mail; since the accountant stopped correcting legal
     * profiles (V20270130000100) the two jobs have different holders, so resending moves to {@link #EINVOICE_MAILS}.
     */
    static final String LEGAL_PROFILES = "customer-legal-profiles";
    /**
     * Send an issued e-invoice's e-mail to its buyer again (QUYET-DINH F1, V20270130000100): Sales, the Sales Manager,
     * the accountant and the administrator - the holders of {@link #LEGAL_PROFILES} UPDATE before the accountant lost
     * it, so nobody who resends today stops. A resource of its own because recording a buyer's e-mail and sending an
     * invoice again are two jobs; the notice that an invoice was not mailed goes to its holders.
     */
    static final String EINVOICE_MAILS = "einvoice-mails";
    /**
     * Every customer's e-invoices and the register (V20270130000100): the accountant, the Sales Manager and the
     * administrator. Without it a reader of {@link #EINVOICES} sees only the invoices of the customers they act for
     * (BR-S12), and a refusal reads as "not found", so an invoice id of another salesperson's customer reveals nothing.
     */
    static final String EINVOICES_ALL_CUSTOMERS = "einvoices-all-customers";
    /**
     * What was sent to and answered by the e-invoice provider for one invoice (V20270130000100): the accountant and the
     * administrator, who ask the provider again; the calls carry the provider's error texts, nothing Sales act on.
     */
    static final String EINVOICE_PROVIDER_CALLS = "einvoice-provider-calls";
    /** Which provider issues and whether complete drafts are issued automatically: the administrator's. */
    static final String SETTINGS = "einvoice-settings";

    private InvoicingResources() {
    }
}
