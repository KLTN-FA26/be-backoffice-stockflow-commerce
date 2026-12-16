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

    /**
     * QUYET-DINH-16-12 C6 (SOAT-CODE-13 N1): what becomes of the plate fee line of a SKU a supplement takes off the
     * order - a making follows the order that pays for it until the plates exist; once they were made for it, the order
     * owes them for good.
     */
    enum Removal {
        /** The order carries no making of the SKU's plates that it would keep: the line goes with the SKU. */
        DROP,
        /**
         * A making the line pays for still prints a SKU the order keeps: the fee stays, the making carried - the line
         * moves to that SKU ({@link #keeperOf}), as a plate fee is a SKU's on the quote (14 BR-17).
         */
        KEEP,
        /** A making the line pays for is made already and the order prints nothing else with it: refused. */
        MADE
    }

    /**
     * For each SKU of {@code removed} (taken off order {@code orderId} by a supplement), read without a lock: what
     * becomes of its plate fee line, against the SKUs the order keeps ({@code kept}: its lines and plate fee lines after
     * the change). A SKU whose sets the order carries no making of is DROP.
     */
    Map<String, Removal> feesOnRemoval(UUID orderId, Collection<String> removed, Collection<String> kept);

    /**
     * For a {@link Removal#KEEP} SKU: the first SKU of {@code kept}, in code order, that prints with a making order
     * {@code orderId} carries and {@code removed} prints with - the SKU the fee line moves to. Null when there is none.
     */
    String keeperOf(UUID orderId, String removed, Collection<String> kept);

    /**
     * The supplement is applied (SOAT-CODE-13 N1): under the plate locks of {@code removed}, after the order, every set
     * order {@code orderId} carries that a SKU of {@code removed} prints with and none of {@code kept} does gives the
     * making back - OWED again, as at a cancellation before production; the live orders printing with it are told.
     *
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SUPPLEMENT_PLATES_MADE} when such a set was
     *                                                      made meanwhile: the order owes it, and nothing is applied
     */
    void giveBackRemoved(UUID orderId, Collection<String> removed, Collection<String> kept, String quoteNumber,
                         UUID by);
}
