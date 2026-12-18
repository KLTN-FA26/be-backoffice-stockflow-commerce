package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when the Accountant costs a route change: when a line's cost rose the Sales Managers decide
 * it, otherwise it was applied at once and the coordinator is told.
 */
public record RouteChangeCosted(UUID routeChangeRequestId, UUID pricingRequestId, String requestNumber,
                                boolean costRose, Instant at) {
}
