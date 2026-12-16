package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.PlateFeeRule;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the quotes ask the plate sets about plate fees (B2.5; KE-HOACH 3.11.5), so a quote's plate fee is decided by its
 * SKU's plate sets, never by the SKU's order history. {@link PlateSetService} answers it; a quote never touches a set's
 * rows.
 */
interface PlateFees {

    /** Every plate set of each SKU, retired ones included, with what {@link PlateFeeRule} decides from. */
    Map<String, List<PlateFeeRule.SetFacts>> feeFacts(Collection<String> skus);

    /**
     * Order {@code orderId} carries the fee of each set of {@code charged} (set id to the SKU charged on it), under the
     * plate locks, after the order; refused 409 {@code QUOTE_PLATE_FEE_REORDER} when another order carries one. A making
     * {@code skus} print with that is still owed afterwards is told to the order's Sales and the Sales Managers
     * (QUYET-DINH-16-12 C5).
     */
    void recordFees(UUID orderId, Map<UUID, String> charged, Collection<String> skus, UUID by);
}
