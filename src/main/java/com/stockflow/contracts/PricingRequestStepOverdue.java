package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b>'s reminder job, once per step, when a pricing request's waiting step is past its due time.
 *
 * @param step {@code ROUTING} (the coordinator) or {@code COSTING} (the Accountant)
 */
public record PricingRequestStepOverdue(UUID pricingRequestId, String requestNumber, String step, Instant dueAt) {
}
