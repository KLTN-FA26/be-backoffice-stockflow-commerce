package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b> when the Production Coordinator confirms a pricing request's delivery schedule can be met
 * (owner 20/12; it names no producer and no warehouse - none is chosen): the Accountant has a request to cost by
 * {@code costDueAt} - unless its costs were {@code reused} from an earlier request with the same fingerprint (D13), when
 * it is costed already and nobody is told to cost it.
 */
public record PricingRequestFeasibilityConfirmed(UUID pricingRequestId, String requestNumber, UUID customerId,
                                                 Instant costDueAt, boolean reused, Instant at) {
}
