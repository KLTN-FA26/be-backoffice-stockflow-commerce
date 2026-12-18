package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when Sales confirm a pricing request or a revision of one (quote rework 18/12, THIET-KE-BE
 * §5): the Production Coordinator has a request to route by {@code routeDueAt}; a customer's design request it answers
 * is closed with it.
 *
 * <p>Facts only. Published inside the transaction that creates the request, delivered after commit.</p>
 *
 * @param source               {@code QUOTE_REQUEST}, {@code REORDER}, {@code REQUOTE}, {@code MERGE} or {@code SUPPLEMENT}
 * @param sourceQuoteRequestId the customer's design request it answers; null for the other sources
 */
public record PricingRequestCreated(UUID pricingRequestId, String requestNumber, int revisionNo, UUID customerId,
                                    String source, UUID sourceQuoteRequestId, Instant routeDueAt, Instant at) {
}
