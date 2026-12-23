package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when the Production Coordinator sends a production order (kltn-docs 17 §4.3 step
 * 7, BR-23; with no approval step since 2026-11-20): once per production order. The <b>notification</b> module tells
 * the warehouse manager(s) of the receiving warehouse what is coming (00 §6: cartons, volume, need-by date) and the
 * holders of {@code production-order-sends:READ} that it was sent.
 *
 * <p>Facts only. Consumers receive it in-process through {@code @ApplicationModuleListener}; see
 * {@code package-info.java} for the rules on changing this contract.</p>
 *
 * @param totalCartons the cartons of every line
 * @param volumeM3     their volume in cubic metres, from each SKU's carton spec - the measure of the warehouse capacity
 *                     board (BE1); null when a SKU has none recorded
 */
public record ProductionOrderSent(UUID eventId, UUID productionOrderId, String code, UUID receivingWarehouseId,
                                  LocalDate needByDate, int totalCartons, BigDecimal volumeM3, Instant sentAt) {
}
