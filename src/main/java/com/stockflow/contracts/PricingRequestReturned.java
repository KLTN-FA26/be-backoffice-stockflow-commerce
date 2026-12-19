package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when a pricing request is sent back to the Sales who confirmed it, from the routing or the
 * costing step. The reason is typed text and stays on the request: an event carries no free text.
 *
 * @param from {@code ROUTING} or {@code COSTING}
 */
public record PricingRequestReturned(UUID pricingRequestId, String requestNumber, UUID customerId, String from,
                                     UUID confirmedBy, Instant at) {
}
