package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Cartons were reduced off an order (P7b; kltn-docs 17 §4.16 step 74, BR-41; 15 BR-37): the customer is no longer owed
 * them nor owes for them. Payment (P8) lowers what is still to collect - the remainder installments, then the unpaid
 * ones from the last - and makes any excess payable to the customer, from this fact. Published inside the order's
 * transaction, after its lock; keyed by {@code reductionId}.
 *
 * @param source {@code SHORTFALL_CARD} (the card that chose REDUCE, {@code sourceId})
 */
public record OrderReduced(UUID eventId, UUID reductionId, UUID orderId, String orderNumber, UUID customerId,
                           String source, UUID sourceId, List<Line> lines, BigDecimal amount, UUID executedBy,
                           Instant executedAt) {

    public OrderReduced {
        lines = List.copyOf(lines);
    }

    /** One order line's cartons reduced, at its unit price with VAT. */
    public record Line(UUID orderLineId, UUID deliveryBatchId, int cartons, BigDecimal unitPriceGross,
                       BigDecimal amount) {
    }
}
