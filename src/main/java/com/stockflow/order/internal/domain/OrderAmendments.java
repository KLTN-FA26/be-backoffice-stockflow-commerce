package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The supplementary quotes applied to orders (flow audit 2026-12-03 §6.4), {@code ordering.order_amendment}: one row per
 * supplement, written in the transaction applying it. Its {@code UNIQUE(supplement_quote_id)} is what makes the
 * application happen once, and inserting it is what lets that transaction write the order's lines
 * ({@code tg_order_amendment} → {@code tg_order_line_frozen}) - so it is written before the order is saved.
 */
public interface OrderAmendments {

    /**
     * One supplement applied.
     *
     * @param quoteNumber      the supplement's number, {@code QT-...-BSn} (read back only)
     * @param contractId       the contract reopened or redone; null when the order had none
     * @param contractRevision that contract's revision after the application; null with it
     */
    record Amendment(UUID id, UUID orderId, UUID supplementQuoteId, String quoteNumber, UUID contractId,
                     Integer contractRevision, BigDecimal totalBefore, BigDecimal totalAfter, Instant appliedAt,
                     UUID appliedBy) { }

    /** Records the application; {@code summary} is a JSON object of what changed (lines added, changed, removed). */
    void record(Amendment amendment, String summary);

    /** Whether the supplement was applied already. */
    boolean applied(UUID supplementQuoteId);

    /** The supplements applied to the order, oldest first. */
    List<Amendment> of(UUID orderId);
}
