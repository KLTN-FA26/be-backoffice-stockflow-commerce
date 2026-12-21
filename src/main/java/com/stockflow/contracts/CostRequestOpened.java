package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b> when a pricing request opens for a customer SKU (ADR-0021; KE-HOACH 3.6, BR-Q20): the
 * Accountant has a SKU to price by {@code dueAt}. A later source joining the open request publishes nothing - the
 * Accountant already has it in the queue.
 *
 * <p>Facts only, and no cost. Published inside the transaction that opens the request, delivered after commit.</p>
 *
 * @param cartons the carton counts asked to be priced, ascending
 * @param source  what opened it: {@code QUOTE_REQUEST}, {@code SALES_ASK}, {@code REQUOTE} or {@code MERGE_ASK}
 */
public record CostRequestOpened(UUID costRequestId, String sku, UUID customerId, List<Integer> cartons, Instant dueAt,
                                String source) {

    public CostRequestOpened {
        cartons = cartons == null ? List.of() : List.copyOf(cartons);
    }
}
