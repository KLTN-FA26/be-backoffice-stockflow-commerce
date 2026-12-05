package com.stockflow.invoicing.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * The e-invoice figures of the accountant's finance overview (owner decision 2026-12-05, "Tổng quan tài chính"): the
 * revenue the issued invoices of a period carry, and how many invoices need the accountant now.
 *
 * <p><b>Revenue</b> is read from the invoices, not from the orders (kltn-docs 17 §4.11, decision D33: "doanh thu" is
 * the invoice book's, "doanh số" the signed orders'): the amount before tax of the invoices in force issued in the period
 * - ISSUED, by issue date. An adjustment invoice carries its own signed difference, so it is added as it stands; an
 * invoice another one REPLACED is left out, the replacement standing in its place, so a replaced sale is counted
 * once. VND only.</p>
 */
public interface EInvoiceFigures {

    /**
     * @param revenueExcludingTax the issued invoices' amounts before tax, adjustments signed
     * @param issued              how many invoices in force were issued in the period (adjustments included)
     * @param stuck               how many wait for the provider's answer longer than the accountants are told about
     *                            ({@code stuck-after}, half an hour by default): sent before {@code stuckSince}
     * @param stuckSince          the instant an invoice still SUBMITTING must have been sent before to count as stuck
     * @param rejected            how many the provider or the tax authority refused and are still REJECTED, now
     * @param issuedLate          how many issued in the period carry the warning ISSUED_LATE (WF-05 Q-10)
     * @param signatureInvalid    how many issued invoices carry the warning SIGNATURE_INVALID, now
     */
    record Figures(BigDecimal revenueExcludingTax, long issued, long stuck, Instant stuckSince, long rejected,
                   long issuedLate, long signatureInvalid) {
    }

    /** The figures of the days {@code from} to {@code to}, both inclusive; the "now" counts as of this instant. */
    Figures figures(LocalDate from, LocalDate to);
}
