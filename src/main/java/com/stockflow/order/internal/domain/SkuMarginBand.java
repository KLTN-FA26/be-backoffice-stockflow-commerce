package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Layer (c) of the margin policy (ADR-0021; KE-HOACH 3.3, 3.10 d/e; BR-Q05, BR-Q06): the Sales Manager's markup pair on
 * one cost sheet in force, for every break, and optionally a pair of its own for some breaks. It is tied to the sheet,
 * not to the SKU (P12): a new cost is looked at again, and "keep as the previous sheet" copies the band
 * ({@link #keptOn}).
 *
 * <p>A reason is required ({@code ck_sku_margin_override_reason}); a pair per break names a break of the sheet
 * ({@code fk_sku_margin_override_break_break}); the band is set, changed or removed only while its sheet is ACTIVE
 * ({@code tg_sku_margin_override_sheet_active}).</p>
 *
 * @param id               the band's own id; null for a band not stored yet
 * @param costSheetId      the sheet it is on
 * @param pair             the pair of every break without one of its own
 * @param breakPairs       pairs of their own, by the break's carton count
 * @param keptFromBandId   "keep as the previous sheet": the band of the superseded sheet it copies, or null
 * @param fromPriceReviewId "approve and keep as the SKU's band" (B2.3): the price review, or null
 */
public record SkuMarginBand(UUID id, UUID costSheetId, MarginPair pair, Map<Integer, MarginPair> breakPairs,
                            String reason, UUID setBy, Instant setAt, UUID keptFromBandId, UUID fromPriceReviewId,
                            long version) {

    public SkuMarginBand {
        Objects.requireNonNull(costSheetId, "costSheetId");
        Objects.requireNonNull(pair, "pair");
        breakPairs = Map.copyOf(new TreeMap<>(breakPairs == null ? Map.of() : breakPairs));
    }

    /**
     * A band set on {@code sheet} now.
     *
     * @throws com.stockflow.common.error.BusinessException {@code MARGIN_OVERRIDE_REASON_REQUIRED} without a reason;
     *         {@code MARGIN_POLICY_INVALID} for a pair per break of a carton count the sheet has no break at;
     *         {@code COST_SHEET_SUPERSEDED} when the sheet is no longer in force
     */
    public static SkuMarginBand set(UUID id, CostSheet sheet, MarginPair pair, Map<Integer, MarginPair> breakPairs,
                                    String reason, UUID setBy, Instant setAt, UUID keptFromBandId, long version) {
        requireActive(sheet);
        String why = PricingRefusals.text(ErrorCode.MARGIN_OVERRIDE_REASON_REQUIRED, "reason", reason);
        if (why == null) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_OVERRIDE_REASON_REQUIRED, "reason",
                    "A SKU's own band needs a reason");
        }
        Map<Integer, MarginPair> own = breakPairs == null ? Map.of() : breakPairs;
        for (Integer minCartons : own.keySet()) {
            if (minCartons == null || !sheet.hasBreakAt(minCartons)) {
                throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "breaks.minCartons",
                        "The cost sheet has no break at " + minCartons + " cartons");
            }
        }
        return new SkuMarginBand(id, sheet.id(), pair, own, why, Objects.requireNonNull(setBy, "setBy"),
                Objects.requireNonNull(setAt, "setAt"), keptFromBandId, null, version);
    }

    /**
     * "Keep as the previous sheet" (KE-HOACH 3.10 e): this band of a superseded sheet copied onto {@code newer}, the
     * sheet that replaced it - the pair, and the pairs of the breaks {@code newer} also has (a pair per break names a
     * break of its own sheet). A reason is still required: the screen offers its default text ("keep the previous
     * sheet's band") for the one click of KE-HOACH 3.3, so the words stay the screen's language, not the server's.
     *
     * @throws com.stockflow.common.error.BusinessException {@code MARGIN_POLICY_INVALID} when {@code newer} is not
     *         the sheet that replaced this band's; {@code MARGIN_OVERRIDE_REASON_REQUIRED} without a reason; {@code COST_SHEET_SUPERSEDED} when {@code newer} is replaced too
     */
    public SkuMarginBand keptOn(UUID newId, CostSheet newer, CostSheet ownSheet, String reason, UUID setBy,
                                Instant setAt) {
        if (!ownSheet.id().equals(costSheetId) || !newer.id().equals(ownSheet.supersededById())) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "keptFromOverrideId",
                    "Only the band of the sheet this one replaced can be kept");
        }
        Map<Integer, MarginPair> kept = new TreeMap<>();
        breakPairs.forEach((minCartons, p) -> {
            if (newer.hasBreakAt(minCartons)) {
                kept.put(minCartons, p);
            }
        });
        return set(newId, newer, pair, kept, reason, setBy, setAt, id, 0);
    }

    /**
     * This band as set from the approved price review {@code reviewId} ("approve and keep as the SKU's band", B2.3):
     * it then copies no other band ({@code ck_sku_margin_override_origin}).
     */
    public SkuMarginBand fromPriceReview(UUID reviewId) {
        return new SkuMarginBand(id, costSheetId, pair, breakPairs, reason, setBy, setAt, null,
                Objects.requireNonNull(reviewId, "reviewId"), version);
    }

    /** The pair a break of {@code minCartons} cartons takes from this band: its own, else the band's. */
    public MarginPair pairAt(int minCartons) {
        return breakPairs.getOrDefault(minCartons, pair);
    }

    private static void requireActive(CostSheet sheet) {
        if (sheet.status() != CostSheet.Status.ACTIVE) {
            throw new com.stockflow.common.error.BusinessException(ErrorCode.COST_SHEET_SUPERSEDED,
                    "Cost sheet " + sheet.id() + " has been replaced", java.util.List.of(),
                    Map.<String, Object>of("activeSheetId", String.valueOf(sheet.supersededById())));
        }
    }
}
