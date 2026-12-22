package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when the customer approves a production order's print sample, so mass printing
 * starts (kltn-docs 17 §4.3 steps 9-10; open question B31): once per production order. The <b>chat</b> module redraws
 * the order's progress card.
 *
 * <p>The sample rounds themselves are 4A-4's; this is what they end with. Facts only, as {@link ProductionOrderSent}.
 * Consumers receive it in-process through {@code @ApplicationModuleListener}; see {@code package-info.java} for the
 * rules on changing this contract.</p>
 */
public record ProductionOrderSampleApproved(UUID eventId, UUID productionOrderId, String code, Instant approvedAt) {
}
