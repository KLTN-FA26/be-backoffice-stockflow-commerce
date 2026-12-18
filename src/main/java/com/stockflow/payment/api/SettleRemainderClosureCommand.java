package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The rest of a contract order was just closed (4B-9, kltn-docs 15 §4.6 step 19, 17 §4.8 step 33): what the order
 * module hands {@link PaymentService#settleRemainderClosure} in the closing transaction.
 *
 * @param closureId         names this closure: payment settles each closure once
 * @param closedAmount      what the goods closed were worth with their VAT - never the mould / print or shipping fee
 *                          lines, which stay owed in full (open questions D30, D32; no shipping fee is waived any more,
 *                          owner decision 18/12/2026)
 * @param feeAmount         an amount agreed with the customer for goods made before the closure, at most
 *                          {@code closedAmount}, with its reason and detail; null for none
 * @param handedOverBatches the order's delivery batches with goods handed over to a carrier (WF-05 TT-5): the others
 *                          are what the closure closed, and their installments are lowered first (15 §4.6 step 19).
 *                          Null when not known: the latest installments first, as before
 * @param deliveringBatches the batches among those with nothing handed over that still have goods to hand over after
 *                          this closure - labelled cartons it keeps (WF4-CLOSE-REST); empty for none. Every other
 *                          batch with nothing handed over is closed whole, and what its installment before delivery
 *                          still owes above the goods closed - its share of the fee lines - is carried onto the
 *                          closure's fee item, due from the closure's day (audit r3 LM-3): that installment's milestone
 *                          and its gate never come. Null when not known: nothing is carried, as before
 * @param feeBearer         who bears {@code feeAmount} (D50): required with a fee, null without one
 *                          ({@link FeeBearer#COMPANY}: the customer is charged nothing, the fee is the company's cost)
 */
public record SettleRemainderClosureCommand(UUID orderId, UUID closureId, BigDecimal closedAmount,
                                            BigDecimal feeAmount, String feeReason, String feeDetail, UUID closedBy,
                                            Instant closedAt, Set<UUID> handedOverBatches,
                                            Set<UUID> deliveringBatches, FeeBearer feeBearer) {

    /** Without a fee bearer: for a closure that keeps no fee. */
    public SettleRemainderClosureCommand(UUID orderId, UUID closureId, BigDecimal closedAmount,
                                         BigDecimal feeAmount, String feeReason, String feeDetail, UUID closedBy,
                                         Instant closedAt, Set<UUID> handedOverBatches, Set<UUID> deliveringBatches) {
        this(orderId, closureId, closedAmount, feeAmount, feeReason, feeDetail, closedBy, closedAt, handedOverBatches,
                deliveringBatches, null);
    }

    /**
     * Without knowing which batches left - the latest installments first - nor which still deliver: nothing carried.
     *
     * @deprecated audit r3 LM-3: pass {@code handedOverBatches} and {@code deliveringBatches}
     */
    @Deprecated
    public SettleRemainderClosureCommand(UUID orderId, UUID closureId, BigDecimal closedAmount, BigDecimal feeAmount,
                                         String feeReason, String feeDetail, UUID closedBy, Instant closedAt) {
        this(orderId, closureId, closedAmount, feeAmount, feeReason, feeDetail, closedBy, closedAt, null, null);
    }

    public SettleRemainderClosureCommand {
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(closureId, "closureId");
        Objects.requireNonNull(closedAmount, "closedAmount");
        Objects.requireNonNull(closedAt, "closedAt");
        if ((feeAmount != null) != (feeBearer != null)) {
            throw new IllegalArgumentException("A fee has its bearer, and no fee has none (D50)");
        }
        handedOverBatches = handedOverBatches == null ? null : Set.copyOf(handedOverBatches);
        deliveringBatches = deliveringBatches == null ? null : Set.copyOf(deliveringBatches);
    }
}
