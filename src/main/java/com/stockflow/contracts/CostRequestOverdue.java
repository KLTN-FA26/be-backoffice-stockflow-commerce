package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>order</b>'s reminder job once per pricing request that passed its due time still open (ADR-0021;
 * KE-HOACH 3.6, BR-Q20): the Accountant is reminded and the Sales Manager told. Facts only, no cost.
 */
public record CostRequestOverdue(UUID costRequestId, String sku, UUID customerId, Instant dueAt) {
}
