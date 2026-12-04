package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 4B-8 (kltn-docs 09 BR-18): why an order on a vehicle may not have its goods handed over now - the vehicle is then
 * refused whole, with every such order listed.
 *
 * @param reasonCode  the first of {@code reasonCodes}, kept for callers that read one reason; the error code the order's own handover would answer (ORDER_BALANCE_NOT_PAID,
 *                    ORDER_ON_HOLD...)
 * @param reasonCodes every reason the order's goods may not leave now, in the order they are checked (at least one)
 * @param amountDue   what its installments still want before the goods leave (zero when that is not the reason)
 * @param batchSeq    the delivery batch on its way out; null for an order without one
 * @param holdReason  the hold reason name while the order is ON_HOLD, else null (used for the refusal message)
 * @param windowStart always null: the first day of the batch's delivery window is not a handover condition (owner
 *                    decision 02/12/2026 evening, 09 BR-04); the component is kept so the shape stays stable
 */
public record HandoverBlock(UUID orderId, String orderNumber, String reasonCode, List<String> reasonCodes,
                            BigDecimal amountDue, String currency, Integer batchSeq, LocalDate windowStart, String holdReason) {

    public HandoverBlock(UUID orderId, String orderNumber, String reasonCode, List<String> reasonCodes,
                         BigDecimal amountDue, String currency, Integer batchSeq, LocalDate windowStart) {
        this(orderId, orderNumber, reasonCode, reasonCodes, amountDue, currency, batchSeq, windowStart, null);
    }


    public HandoverBlock {
        reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
    }
}
