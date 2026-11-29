package com.stockflow.payment.api;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * When delivery batches were delivered in full (HOP-DONG-API-2 §C6 BS3): the accountant's installment lists show it
 * beside an installment tied to a batch ("Đợt giao N: đã giao ngày X"), so what was delivered and not collected reads
 * without opening the order.
 *
 * <p>An interface in {@code payment :: api} implemented <b>by the order module</b>, as {@link InstallmentOrders} is:
 * {@code order} already depends on {@code payment :: api}, so payment asking the order module directly would close a
 * cycle. Asked once per page of installments, for every batch of the page at once.</p>
 */
public interface BatchDeliveries {

    /**
     * Of {@code deliveryBatchIds}, those delivered in full - every unit delivered, or closed after a delivery - with the
     * moment, as {@link InstallmentOrders#batchesDeliveredAt} works it out (the moment an installment after delivery tied
     * to the batch counts from). A batch not delivered in full, or unknown, is not a key. Empty in, empty out.
     */
    Map<UUID, Instant> deliveredAt(Collection<UUID> deliveryBatchIds);
}
