package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when the Production Coordinator asks to change a costed pricing request's route: the
 * Accountant has the change to cost.
 *
 * @param requestNumber the pricing request's number
 */
public record RouteChangeRequested(UUID routeChangeRequestId, UUID pricingRequestId, String requestNumber,
                                   Instant at) {
}
