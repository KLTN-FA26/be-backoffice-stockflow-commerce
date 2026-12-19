package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when a route change is applied (approved, or costed with no cost risen) or rejected. Sales
 * of the order are told the plan changed - never which producer: Sales do not learn who prints a customer's goods.
 *
 * @param outcome {@code APPLIED} or {@code REJECTED}
 * @param orderId the order of the pricing request, if one was placed; else null
 */
public record RouteChangeDecided(UUID routeChangeRequestId, UUID pricingRequestId, String requestNumber,
                                 String outcome, UUID orderId, Instant at) {
}
