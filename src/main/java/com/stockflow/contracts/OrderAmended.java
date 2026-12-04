package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when the customer accepted a supplementary quote and its order was amended in the
 * same transaction (flow audit 2026-12-03 §6.4): lines added, changed or removed, the fee lines and the total worked
 * out again, and the order's contract reopened at its next revision when it had been sent. Once per supplement
 * ({@code order_amendment.supplement_quote_id} is unique).
 *
 * <p>Facts only, no free text: who reads it (the chat card of the contract, Sales' bell) words it in their own
 * language.</p>
 *
 * @param supplementNumber  the supplement's number, {@code QT-...-BSn}
 * @param contractId        the contract reopened or redone; null when the order had none
 * @param contractRevision  that contract's revision now; null with it
 * @param totalBefore       the order's total with tax before the amendment
 * @param totalAfter        and after
 */
public record OrderAmended(
        UUID orderId,
        String orderNumber,
        UUID customerId,
        UUID supplementQuoteId,
        String supplementNumber,
        UUID contractId,
        Integer contractRevision,
        BigDecimal totalBefore,
        BigDecimal totalAfter,
        UUID amendedBy,
        Instant amendedAt
) {
}
