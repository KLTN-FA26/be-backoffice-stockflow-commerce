package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.PlateFeeRule;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
     * The day each SKU's plates are kept until, as the customer is told it ({@link PlateFeeRule#keptUntil}, decision
     * of 19/12/2026): the one source of the back office's quote screen and the customer's portal. A SKU with no day to
     * show is absent.
     */
    Map<String, java.time.LocalDate> keptUntil(Collection<String> skus);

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
         * moves to that SKU ({@link #keepersOf}), as a plate fee is a SKU's on the quote (14 BR-17).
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

    /** The DRAFT quotes with a SKU printing with one of {@code setIds}, or with a set built on one, in id order. */
    List<UUID> draftQuotesPrintingWith(Collection<UUID> setIds);

    /**
     * For a {@link Removal#KEEP} SKU: the SKUs of {@code kept}, in code order, that print with a making order
     * {@code orderId} carries and {@code removed} prints with - those the fee line may move to. {@code kept} are SKUs the
     * order had before the supplement and keeps (SOAT-CODE-14 M1: never a SKU the supplement adds).
     */
    List<String> keepersOf(UUID orderId, String removed, Collection<String> kept);

    /**
     * SOAT-CODE-14 M1: the makings order {@code orderId} carries that it no longer prints once a supplement leaves it
     * only {@code kept} of the SKUs it has (its lines and plate fee lines) - not made yet, so given back at the
     * application unless the supplement charges them again. A SKU the supplement adds that prints with one of them is
     * judged as if it were owed: its own plate fee pays for it.
     */
    Set<UUID> givenBackOn(UUID orderId, Collection<String> kept);

    /**
     * SOAT-CODE-14 M2: applying a supplement takes the plate locks it will need once, before anything is written - those
     * of {@code skus} and of the sets {@code sets} and those the order carries, sorted, then the rows - so that giving
     * makings back and recording the new ones only take locks already held. SOAT-CODE-15 P5: only when a plate making
     * is involved - {@code plateFeeLines} (the supplement charges a plate fee), a plate fee line of the order, a set it
     * carries or one of {@code sets}, or a SKU of {@code skus} printing with a set whose fee state is not NONE; a
     * supplement with none of these takes no plate lock.
     */
    void lockForSupplement(UUID orderId, Collection<String> skus, Collection<UUID> sets, boolean plateFeeLines);

    /**
     * The supplement is applied (SOAT-CODE-13 N1): under the plate locks of {@code removed}, after the order, every set
     * order {@code orderId} carries that a SKU of {@code removed} prints with and none of {@code kept} does gives the
     * making back - OWED again, as at a cancellation before production; the live orders printing with it are told. A set
     * the supplement charges again ({@code chargedAgain}: the fee of a SKU it adds pays for it, SOAT-CODE-14 M1) stays
     * CARRIED by the order: it changes fee line, not payer.
     *
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SUPPLEMENT_PLATES_MADE} when such a set was
     *                                                      made meanwhile: the order owes it, and nothing is applied
     */
    void giveBackRemoved(UUID orderId, Collection<String> removed, Collection<String> kept,
                         Collection<UUID> chargedAgain, String quoteNumber, UUID by);
}
