package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.QuoteStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A {@link Quotes.QuoteView} built by hand for a unit test, by its first fields only: the shortened constructors the
 * record had went with the quote rework of 18/12 (ADR-0022), and a test that renders a quote or links a card needs
 * none of what follows them (names, the price check, the delivery plan, merge asks, the pricing request).
 */
final class QuoteViews {

    private QuoteViews() {
    }

    static Quotes.QuoteView of(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                               Instant validUntil, String terms, LocalDate requestedDeliveryDate, boolean legacy,
                               List<Quotes.LineView> lines, List<Quotes.FeeView> fees, boolean priced,
                               Quotes.Totals proposed, Quotes.Totals accepted, BigDecimal proposedTotal,
                               BigDecimal acceptedTotal, Instant sentAt, UUID sentBy, Instant respondedAt,
                               UUID respondedBy, String customerFeedback, String cancellationReason,
                               Quotes.ConvertedOrder convertedOrder, Instant convertedAt,
                               List<Quotes.Transition> history, Instant createdAt, String createdBy, long version) {
        return planned(id, quoteNumber, customerId, status, revision, validUntil, terms, requestedDeliveryDate, legacy,
                lines, fees, priced, proposed, accepted, proposedTotal, acceptedTotal, sentAt, sentBy, respondedAt,
                respondedBy, customerFeedback, cancellationReason, convertedOrder, convertedAt, history, createdAt,
                createdBy, version, null, null, null);
    }

    /** {@code q} with a delivery plan: its planned deliveries and the delivery province. */
    static Quotes.QuoteView planned(Quotes.QuoteView q, Integer batches, String provinceCode, String provinceName) {
        return planned(q.id(), q.quoteNumber(), q.customerId(), q.status(), q.revision(), q.validUntil(), q.terms(),
                q.requestedDeliveryDate(), q.legacy(), q.lines(), q.fees(), q.priced(), q.proposed(), q.accepted(),
                q.proposedTotal(), q.acceptedTotal(), q.sentAt(), q.sentBy(), q.respondedAt(), q.respondedBy(),
                q.customerFeedback(), q.cancellationReason(), q.convertedOrder(), q.convertedAt(), q.history(),
                q.createdAt(), q.createdBy(), q.version(), batches, provinceCode, provinceName);
    }

    private static Quotes.QuoteView planned(UUID id, String quoteNumber, UUID customerId, QuoteStatus status,
                                            int revision, Instant validUntil, String terms,
                                            LocalDate requestedDeliveryDate, boolean legacy,
                                            List<Quotes.LineView> lines, List<Quotes.FeeView> fees, boolean priced,
                                            Quotes.Totals proposed, Quotes.Totals accepted, BigDecimal proposedTotal,
                                            BigDecimal acceptedTotal, Instant sentAt, UUID sentBy,
                                            Instant respondedAt, UUID respondedBy, String customerFeedback,
                                            String cancellationReason, Quotes.ConvertedOrder convertedOrder,
                                            Instant convertedAt, List<Quotes.Transition> history, Instant createdAt,
                                            String createdBy, long version, Integer batches, String provinceCode,
                                            String provinceName) {
        return new Quotes.QuoteView(id, quoteNumber, customerId, status, revision, validUntil, terms,
                requestedDeliveryDate, legacy, lines, fees, priced, proposed, accepted, proposedTotal, acceptedTotal,
                sentAt, sentBy, respondedAt, respondedBy, customerFeedback, cancellationReason, convertedOrder,
                convertedAt, history, createdAt, createdBy, version, null, null, null, null, false, null, null,
                batches, provinceCode, provinceName, null, null, null, null, false, false, null, null, List.of(),
                null, 0, List.of(), null, null, List.of(), false);
    }
}
