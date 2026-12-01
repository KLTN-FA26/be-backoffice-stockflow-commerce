package com.stockflow.order.internal.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Keeps the shipping budget of each quote revision sent (shipping fee plan 2026-12-01, VC-14, KE-HOACH A.4;
 * HOP-DONG-API §1.8): the budget, the contingency, the price sources and the surcharges Sales set, as they stood when
 * the customer received the offer, so the fee can later be compared with what the trucks cost and each carton's budget
 * travels to the order (VC-11). Staff only; never on the quote the customer sees.
 *
 * <p>Called by {@link QuoteService}, implemented by the estimate service of the same module. A required dependency since
 * the budget: a send that cannot record its snapshot fails rather than go out without one.</p>
 */
public interface QuoteShippingSnapshots {

    /**
     * Called inside the transaction that makes the quote SENT ({@code POST /sending} and a {@code /price-approval} that
     * sends): appends the SENT row copied from the budget estimate matching the offer.
     *
     * @return the budget of one carton of each line by SKU, from the matching estimate; a line without one (not
     *         measured, or nothing priced) is absent
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SHIPPING_ESTIMATE_STALE} when no budget
     *         was estimated for exactly this offer
     */
    Map<String, BigDecimal> recordAtSend(UUID quoteId, int revision, Integer plannedDeliveryBatches,
                                         List<SentLine> lines, UUID sentBy, Instant sentAt, SentFreight freight);

    /**
     * Refuses an offer no budget was estimated for, before anything changes - the same match as
     * {@link #recordAtSend}, for a quote going to the Sales Manager first (a quote that could not be sent is not put in
     * front of them).
     *
     * @throws com.stockflow.common.error.BusinessException 409 {@code QUOTE_SHIPPING_ESTIMATE_STALE}
     */
    void requireBudgetMatches(UUID quoteId, String quoteNumber, Integer plannedDeliveryBatches, SentFreight freight);

    /** The quote's newest budget estimate asked on demand, of any revision; empty when none. */
    Optional<LatestBudget> latestBudget(UUID quoteId);

    /**
     * A line of the revision sent.
     *
     * @param sku                the customer's own SKU code
     * @param cartons            how many cartons the line quotes
     * @param batchCartons       its cartons per planned batch (VC-10)
     * @param surchargePerCarton the shipping surcharge per carton Sales set (VC-2)
     */
    record SentLine(String sku, int cartons, List<Integer> batchCartons, BigDecimal surchargePerCarton) {

        /** A line with no batches or surcharge. */
        public SentLine(String sku, int cartons) {
            this(sku, cartons, null, null);
        }
    }

    /**
     * The shipping of the revision sent, as the v3 fingerprint reads it (HOP-DONG-API §1.8).
     *
     * @param deliveryAddressKey the route the offer is delivered on: the snapshot's province, ward, lines and point, or
     *                           {@code province:} and the province ({@link QuoteShippingEstimateService#addressKey})
     * @param shippingFee        the SHIPPING_FEE amount sent, whole VND, 0 for none
     */
    record SentFreight(UUID originWarehouseId, String deliveryAddressKey, List<SentLine> lines, BigDecimal shippingFee) {

        public SentFreight {
            lines = List.copyOf(lines);
        }
    }

    /**
     * A budget estimate as the quote's view shows it beside the offer (HOP-DONG-API §3.3 Q2 {@code freight}).
     *
     * @param fingerprint  what it was estimated for: it matches the offer when the offer's fingerprint is the same
     * @param suggestedFee {@code sum of s_i x c_i}; null when not priced
     */
    record LatestBudget(UUID estimateId, String fingerprint, String status, String notPricedReason, String routeKind,
                        BigDecimal contingencyPercent, BigDecimal estimatedCost, BigDecimal budget,
                        BigDecimal suggestedFee, Instant computedAt, UUID computedBy) {
    }
}
