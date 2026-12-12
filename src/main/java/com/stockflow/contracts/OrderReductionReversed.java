package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A reduction was reversed (P7b; TT-9; why is kept on {@code ordering.order_reduction.revert_reason}): a correction of the delivery found the cartons were received after all, so the
 * order owes for them again. Payment (P8) undoes what {@link OrderReduced} {@code reductionId} lowered.
 */
public record OrderReductionReversed(UUID eventId, UUID reductionId, UUID orderId, String orderNumber,
                                     UUID customerId, BigDecimal amount, UUID reversedBy,
                                     Instant reversedAt) {
}
