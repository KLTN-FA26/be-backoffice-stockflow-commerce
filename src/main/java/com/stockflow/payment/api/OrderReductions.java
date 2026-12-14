package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * The money of a reduction ("bớt", kltn-docs 15 §4.6 step 19b, BR-37; TT-2): what the order no longer owes for the
 * cartons reduced comes off its installments, and what was paid above that is owed to the customer. Called by the order
 * module in the transaction that writes the reduction, after the order's row lock - the lock order every money movement
 * keeps - so the reduction and its money commit together. A reduction is final (GT-43, 14/12/2026): there is no
 * reversal, so its money is never given back.
 *
 * <p>An interface of {@code payment :: api} implemented here; {@code order} already depends on it.</p>
 */
public interface OrderReductions {

    /**
     * Lowers what the order's installments still owe by {@code amount}: the remainders ("phần còn lại") of the batches the
     * reduced cartons belong to first - none split, the installments tied to those batches - then the rest from the
     * last; never a fee item, never what was paid. What is left is a sum payable to the customer (a
     * {@code REDUCTION} payable). Once per reduction; an order without installments (no signed contract) is skipped.
     */
    void settle(SettleReductionCommand command);

    /**
     * @param deliveryBatchIds the batches the reduced cartons belong to (empty: none known)
     * @param amount           the value of the cartons reduced with their VAT, whole VND, &gt; 0
     */
    record SettleReductionCommand(UUID orderId, UUID reductionId, Set<UUID> deliveryBatchIds, BigDecimal amount,
                                  UUID by, Instant at) {

        public SettleReductionCommand {
            deliveryBatchIds = deliveryBatchIds == null ? Set.of() : Set.copyOf(deliveryBatchIds);
        }
    }
}
