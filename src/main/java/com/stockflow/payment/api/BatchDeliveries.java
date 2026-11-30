package com.stockflow.payment.api;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * When delivery batches were delivered in full (HOP-DONG-API-2 §C6 BS3): the accountant's installment lists show it
 * beside an installment tied to a batch ("Đợt giao N: đã giao ngày X"), so what was delivered and not collected reads
 * without opening the order - and whether a batch was closed before it was delivered, so an installment tied to it reads
 * "đã đóng" rather than "chưa giao".
 *
 * <p>An interface in {@code payment :: api} implemented <b>by the order module</b>, as {@link InstallmentOrders} is:
 * {@code order} already depends on {@code payment :: api}, so payment asking the order module directly would close a
 * cycle. Asked once per page of installments, for every batch of the page at once.</p>
 */
public interface BatchDeliveries {

    /**
     * Where a batch stands for the installments tied to it.
     *
     * @param deliveredAt when it was delivered in full - every unit delivered, or closed after a delivery - as
     *                    {@link InstallmentOrders#batchesDeliveredAt} works it out; null while it is not
     * @param closed      its order was closed (cancelled, its rest closed, or completed) before it was delivered in
     *                    full: the schedule shows it CLOSED. With {@code deliveredAt} null, nothing of it was ever
     *                    delivered - an installment tied to it is not "delivered, not collected" (BE-2 review, business
     *                    m3)
     */
    record BatchDelivery(Instant deliveredAt, boolean closed) {
    }

    /**
     * Of {@code deliveryBatchIds}, those delivered in full or closed, with how. A batch neither delivered in full nor
     * closed, or unknown, is not a key. Empty in, empty out.
     */
    Map<UUID, BatchDelivery> of(Collection<UUID> deliveryBatchIds);

    /**
     * Of {@code deliveryBatchIds}, those delivered in full, with the moment (the moment an installment after delivery
     * tied to the batch counts from): {@link #of} without the closed ones.
     */
    default Map<UUID, Instant> deliveredAt(Collection<UUID> deliveryBatchIds) {
        Map<UUID, Instant> delivered = new java.util.HashMap<>();
        of(deliveryBatchIds).forEach((batch, state) -> {
            if (state.deliveredAt() != null) {
                delivered.put(batch, state.deliveredAt());
            }
        });
        return delivered;
    }

    /**
     * Of {@code deliveryBatchIds}, those closed with nothing delivered in full ({@link BatchDelivery#closed} and no
     * {@link BatchDelivery#deliveredAt}): an installment after delivery tied to one falls due with the order's closure,
     * not with a delivery, so it is not "delivered, not collected" (BE-2 review, business m3). {@link #of} without the
     * others; the order module answers it without working out the batches of orders that cannot have closed (BE-2
     * re-review N-1). Empty in, empty out.
     */
    default java.util.Set<UUID> closedUndelivered(Collection<UUID> deliveryBatchIds) {
        java.util.Set<UUID> closed = new java.util.HashSet<>();
        of(deliveryBatchIds).forEach((batch, state) -> {
            if (state.closed() && state.deliveredAt() == null) {
                closed.add(batch);
            }
        });
        return closed;
    }
}
