package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when an order's delivery address really changes (the same address again publishes
 * nothing).
 *
 * <p>Fulfillment reads it (LC-DOIDC, owner decision 2026-12-02): the label of a carton prints the address, so every
 * carton of the order that has a label and has not left yet gets its label printed again at the next version (reason
 * {@code SPEC_CHANGED}); the old label is void and the carton needs its new label stuck and scanned.</p>
 *
 * See {@code package-info.java} for the rules on changing this contract.
 */
public record OrderShippingAddressChanged(
        UUID orderId,
        String orderNumber,
        Instant changedAt
) {
}
