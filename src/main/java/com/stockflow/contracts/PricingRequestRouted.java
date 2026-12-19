package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when the Production Coordinator locks or corrects a pricing request's route (THIET-KE-BE
 * §5): the Accountant has a request to cost by {@code costDueAt} - unless its costs were {@code reused} from an earlier
 * request with the same fingerprint (D13), when it is costed already and nobody is told to cost it.
 *
 * @param cause {@code INITIAL} or {@code CORRECTION}
 */
public record PricingRequestRouted(UUID pricingRequestId, String requestNumber, UUID customerId, int routeNo,
                                   String cause, Instant costDueAt, boolean reused, Instant at) {
}
