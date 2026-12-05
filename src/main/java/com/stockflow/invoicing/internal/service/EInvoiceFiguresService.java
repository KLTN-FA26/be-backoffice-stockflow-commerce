package com.stockflow.invoicing.internal.service;

import com.stockflow.invoicing.api.EInvoiceFigures;
import com.stockflow.invoicing.internal.repository.EInvoiceFiguresAdapter;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * {@link EInvoiceFigures}: the counts of {@link EInvoiceFiguresAdapter}, with "stuck" read against the same
 * {@code stuck-after} the accountants are told about a submission by ({@link EInvoiceWorkQueues}), so the overview
 * counts the invoices that notice named.
 */
@Service
class EInvoiceFiguresService implements EInvoiceFigures {

    private final EInvoiceFiguresAdapter figures;
    private final InvoicingProperties properties;
    private final Clock clock;

    EInvoiceFiguresService(EInvoiceFiguresAdapter figures, InvoicingProperties properties, Clock clock) {
        this.figures = figures;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public Figures figures(LocalDate from, LocalDate to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Instant stuckSince = clock.instant().minus(properties.stuckAfter());
        var counts = figures.counts(from, to, stuckSince);
        return new Figures(counts.revenueExcludingTax(), counts.issued(), counts.stuck(), stuckSince,
                counts.rejected(), counts.issuedLate(), counts.signatureInvalid());
    }
}
