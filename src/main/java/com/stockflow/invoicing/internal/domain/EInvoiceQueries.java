package com.stockflow.invoicing.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Port: the lists read off e-invoices - the accountant's work list and the period register. Read models, each one
 * statement; an invoice that is acted on is loaded as the aggregate.
 */
public interface EInvoiceQueries {

    /** A row of the accountant's list. */
    record Listing(UUID id, String code, EInvoiceType type, EInvoiceStatus status, boolean adjusted, UUID orderId,
                   String orderNumber, UUID shipmentId, String shipmentCode, UUID customerId, String buyerName,
                   String buyerTaxCode, LocalDate issueDate, Instant issueDueAt, String templateCode, String symbol,
                   Integer invoiceNumber, BigDecimal subtotal, BigDecimal taxTotal, BigDecimal grandTotal,
                   String warnings, String rejectionCode, Instant issuedAt, String correctionBasis,
                   Instant reversedAt, LocalDate deliveredOn) {
    }

    /**
     * What to list; every field is optional.
     *
     * @param dueBefore  invoices not yet issued whose deadline is before this instant: what is late or about to be
     * @param customerIn only the invoices of these customers - the reader's reach (role screens C-I: Sales read the
     *                   invoices of the customers they act for); null for every customer. An empty set lists nothing:
     *                   a reach that names no customer is never read as "no restriction"
     * @param submittedBefore invoices still SUBMITTING that were sent before this instant: the finance overview's
     *                   "stuck at the provider" (owner decision 2026-12-05), which reads {@code stuck-after} back
     */
    record Filter(EInvoiceStatus status, EInvoiceType type, UUID orderId, UUID customerId, LocalDate issuedFrom,
                  LocalDate issuedTo, Instant dueBefore, EInvoice.Warning warning,
                  java.util.Collection<UUID> customerIn, Instant submittedBefore) {

        public Filter {
            customerIn = customerIn == null ? null : java.util.Set.copyOf(customerIn);
        }

        /** Every filter but the stuck submissions. */
        public Filter(EInvoiceStatus status, EInvoiceType type, UUID orderId, UUID customerId, LocalDate issuedFrom,
                      LocalDate issuedTo, Instant dueBefore, EInvoice.Warning warning,
                      java.util.Collection<UUID> customerIn) {
            this(status, type, orderId, customerId, issuedFrom, issuedTo, dueBefore, warning, customerIn, null);
        }

        /** Every filter but the reader's reach: every customer's invoices. */
        public Filter(EInvoiceStatus status, EInvoiceType type, UUID orderId, UUID customerId, LocalDate issuedFrom,
                      LocalDate issuedTo, Instant dueBefore, EInvoice.Warning warning) {
            this(status, type, orderId, customerId, issuedFrom, issuedTo, dueBefore, warning, null);
        }

        /** Every filter but the warning (WF-05 Q-10: "issued late" is the warning ISSUED_LATE). */
        public Filter(EInvoiceStatus status, EInvoiceType type, UUID orderId, UUID customerId, LocalDate issuedFrom,
                      LocalDate issuedTo, Instant dueBefore) {
            this(status, type, orderId, customerId, issuedFrom, issuedTo, dueBefore, null, null);
        }

        /** The same filter, held to {@code customers} (null: every customer). */
        public Filter within(java.util.Collection<UUID> customers) {
            return new Filter(status, type, orderId, customerId, issuedFrom, issuedTo, dueBefore, warning, customers,
                    submittedBefore);
        }
    }

    /** A page of invoices, the one changed last first (WF-05, owner decision SORT-COL-0303), under every filter. */
    List<Listing> list(Filter filter, int offset, int limit);

    long count(Filter filter);

    /**
     * The customer an invoice is issued to, read alone - what decides whether a reader may see it before anything else
     * of it is read (role screens C-I); empty for no such invoice.
     */
    java.util.Optional<UUID> customerOf(UUID invoiceId);

    /**
     * The adjustments and the replacement of an invoice, voided ones too, oldest first: those that name it, and the
     * trade-discount adjustments that list it.
     */
    List<Listing> correctionsOf(UUID invoiceId);

    /**
     * A page of the invoices issued to one customer, the newest invoice date first: what the customer sees on the
     * portal. Issued ones only - ISSUED, and REPLACED so the customer still finds the invoice a replacement names; a
     * draft, a refused or a voided invoice is the seller's working paper and never the customer's.
     *
     * @param orderId only the invoices of this order; null for every order. The customer stays the bound that counts:
     *                another customer's order id finds nothing, exactly as an order with no invoice yet does
     */
    List<Listing> issuedTo(UUID customerId, UUID orderId, int offset, int limit);

    long countIssuedTo(UUID customerId, UUID orderId);

    /** An invoice named by another one: its id and its code. */
    record Reference(UUID id, String code) {
    }

    /**
     * How an issued invoice stands in a replacement chain, as its buyer may read it (TT 91 Điều 10).
     *
     * @param replaces   the invoice this replacement replaces; null on anything but a replacement
     * @param replacedBy the issued invoice that replaced this one - itself possibly replaced again since, the chain
     *                   followed one link at a time; null while no replacement of it has been issued, a draft or one at
     *                   the provider included
     */
    record Replacements(Reference replaces, Reference replacedBy) {

        public static final Replacements NONE = new Replacements(null, null);
    }

    /**
     * The replacement links of those of {@code invoiceIds} issued to {@code customerId}, in one statement for a page of
     * them. Only invoices the customer may see are named - ISSUED or REPLACED, and its own - so a replacement still a
     * draft, refused or at the provider is not one. An id without a link has no entry.
     */
    java.util.Map<UUID, Replacements> replacementsOf(UUID customerId, java.util.Collection<UUID> invoiceIds);

    /**
     * The one invoice issued to {@code customerId}; empty for a draft, for another customer's invoice and for no
     * invoice alike - the caller cannot tell which, and neither can whoever asked.
     */
    java.util.Optional<Listing> findIssuedTo(UUID customerId, UUID id);

    /**
     * Those of {@code shipmentIds} that have an invoice in force: ISSUED, and not an adjustment - an original, or the
     * invoice that replaced it. What an order's completion asks about its delivered shipments.
     *
     * <p>WF-05 HĐ-3: an original reversed because its delivery was corrected to a failure is not in force - the
     * shipment delivered again counts once its new original is issued - and a shipment whose reversal is not issued yet
     * counts as not invoiced: until it is, an invoice stands in law for goods the customer did not receive.</p>
     */
    java.util.Set<UUID> invoicedAmong(java.util.Collection<UUID> shipmentIds);

    /**
     * Whether the order has an invoice of its shipping fee rest that is not issued yet: drawn up and not voided, and
     * still a draft, at the provider, or refused.
     */
    boolean shippingFeeInvoiceUnissued(UUID orderId);

    /**
     * One issued invoice in the register of a period ("bảng kê hoá đơn"), as the accountant declares it: who it was
     * issued to, and its amount and tax - in total and <b>by VAT rate</b>. The VAT return asks for the sales and the
     * tax of each rate apart (0%, 5%, 10%, and the reduced 8%), and one invoice may carry lines at two rates; a
     * register with one amount per invoice could not be declared from without opening every invoice.
     *
     * @param status ISSUED, or REPLACED for one another invoice has since replaced
     * @param byRate the invoice's amount and tax at each rate of its lines, lowest rate first (signed, as the lines
     *               are: an adjustment that reduces is below zero); empty for an invoice of note lines only
     */
    record RegisterEntry(String templateCode, String symbol, int invoiceNumber, LocalDate issueDate,
                         EInvoiceType type, EInvoiceStatus status, boolean adjusted, String buyerName,
                         String buyerTaxCode, String buyerAddress, String orderNumber, BigDecimal subtotal,
                         BigDecimal taxTotal, BigDecimal grandTotal, String taxAuthorityCode, String lookupCode,
                         String originalReference, List<TaxRateTotal> byRate) {

        public RegisterEntry {
            byRate = byRate == null ? List.of() : List.copyOf(byRate);
        }

        /** An entry whose amounts by rate are not known; they read as none. */
        public RegisterEntry(String templateCode, String symbol, int invoiceNumber, LocalDate issueDate,
                             EInvoiceType type, EInvoiceStatus status, boolean adjusted, String buyerName,
                             String buyerTaxCode, String buyerAddress, String orderNumber, BigDecimal subtotal,
                             BigDecimal taxTotal, BigDecimal grandTotal, String taxAuthorityCode, String lookupCode,
                             String originalReference) {
            this(templateCode, symbol, invoiceNumber, issueDate, type, status, adjusted, buyerName, buyerTaxCode,
                    buyerAddress, orderNumber, subtotal, taxTotal, grandTotal, taxAuthorityCode, lookupCode,
                    originalReference, List.of());
        }
    }

    /** Every invoice issued with a date from {@code from} to {@code to}, both included, by symbol and number. */
    List<RegisterEntry> register(LocalDate from, LocalDate to);
}
