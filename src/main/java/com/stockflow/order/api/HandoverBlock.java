package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 4B-8 (kltn-docs 09 BR-18): what stands in the way of an order on a vehicle having its goods handed over now. Some
 * reasons refuse the vehicle whole (a hold, a cancelled order), others are warnings only and never refuse it (owner
 * decision 02/12/2026, 09 BR-04): money owed before delivery ({@code ORDER_BALANCE_NOT_PAID}) and a delivery window
 * not open yet ({@code DELIVERY_BATCH_WINDOW_NOT_OPEN}) - {@link #refusesHandover()} tells them apart.
 *
 * @param reasonCode  the first of {@code reasonCodes}, kept for callers that read one reason; the error code the order's own handover would answer (ORDER_BALANCE_NOT_PAID,
 *                    DELIVERY_BATCH_WINDOW_NOT_OPEN, ORDER_ON_HOLD...)
 * @param reasonCodes every reason the order's goods may not leave now, in the order they are checked (at least one)
 * @param amountDue   what its installments still want before the goods leave (zero when that is not the reason)
 * @param batchSeq    the delivery batch on its way out; null for an order without one
 * @param windowStart the first day that batch may be handed over; null when it has none
 */
public record HandoverBlock(UUID orderId, String orderNumber, String reasonCode, List<String> reasonCodes,
                            BigDecimal amountDue, String currency, Integer batchSeq, LocalDate windowStart) {

    public HandoverBlock {
        reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
    }

    /** Reasons shown as warnings at loading start and before signing, never refusing the handover (09 BR-04). */
    public static final Set<String> WARNING_ONLY = Set.of("ORDER_BALANCE_NOT_PAID", "DELIVERY_BATCH_WINDOW_NOT_OPEN");

    /** Whether any reason refuses the handover, rather than only warning about it. */
    public boolean refusesHandover() {
        List<String> codes = !reasonCodes.isEmpty() ? reasonCodes
                : reasonCode == null ? List.of() : List.of(reasonCode);
        return codes.isEmpty() || codes.stream().anyMatch(code -> !WARNING_ONLY.contains(code));
    }
}
