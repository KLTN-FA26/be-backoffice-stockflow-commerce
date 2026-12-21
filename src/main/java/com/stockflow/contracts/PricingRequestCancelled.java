package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/** Published by <b>order</b> when Sales cancel a pricing request: whoever held its waiting step is told. */
public record PricingRequestCancelled(UUID pricingRequestId, String requestNumber, UUID customerId, Instant at) {
}
