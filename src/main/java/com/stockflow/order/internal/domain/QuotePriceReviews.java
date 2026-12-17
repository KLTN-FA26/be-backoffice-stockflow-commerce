package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port of the submissions of quotes' prices to the Sales Manager ({@code ordering.quote_price_review} and
 * its lines {@code quote_price_review_line}; ADR-0021, KE-HOACH 3.7, 3.8, THIET-KE c.10, c.11): one row per
 * submission, with every break as it was submitted and, once approved, as it was measured again at the approval (D1) -
 * a cost or a policy changed since alters neither.
 * Joins the caller's transaction; the quote's row lock serialises every write of one quote's reviews.
 */
public interface QuotePriceReviews {

    enum Outcome { PENDING, APPROVED, REJECTED, WITHDRAWN }

    /** What a review line is about: a goods break, or (B2.5) a plate fee. */
    enum Kind { GOODS, PLATE_FEE }

    /**
     * Which figures a review line holds (owner decision D1): those the quote was submitted with, or those measured again
     * at the approval - the costs and policy of the approval day, the ones frozen on the quote.
     */
    enum Stage { SUBMITTED, APPROVED }

    /**
     * One break as submitted, per unit.
     *
     * @param minCartons     the break's cartons; null for a plate fee
     * @param suggestedPrice null for a plate fee
     * @param pair           the markup pair of the band; null for a plate fee
     * @param bandLayer      {@link BandSnapshot.Layer}; null for a plate fee
     */
    record Line(Kind kind, int lineNo, String sku, Integer minCartons, BigDecimal price, BigDecimal unitCost,
                BigDecimal floorPrice, BigDecimal suggestedPrice, MarginPair pair, BandSnapshot.Layer bandLayer,
                UUID costSheetId, PriceZone zone) {

        public Line {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(zone, "zone");
        }

        /** A goods break as the send measured it. */
        public static Line goods(int lineNo, String sku, int minCartons, BigDecimal price, BandSnapshot band) {
            return new Line(Kind.GOODS, lineNo, sku, minCartons, price, band.unitCost(), band.floorUnitPrice(),
                    band.suggestedUnitPrice(), band.pair(), band.layer(), band.costSheetId(), band.zone());
        }

        /**
         * B2.5: a plate fee as sent - its floor the plates' cost (no markup, KE-HOACH 3.11.5), at or above it or below
         * it; no cartons, no suggested price, no pair.
         */
        public static Line plateFee(int lineNo, String sku, BigDecimal price, BigDecimal cost, PriceZone zone) {
            if (zone != PriceZone.AT_OR_ABOVE_SUGGESTED && zone != PriceZone.BELOW_FLOOR) {
                throw new IllegalArgumentException("A plate fee is at or above its floor, or below it");
            }
            return new Line(Kind.PLATE_FEE, lineNo, sku, null, price, cost, cost, null, null, null, null, zone);
        }

        /**
         * Whether the line is priced under its cost, so that approving it needs the reason written down (BR-Q15): a
         * break BELOW_COST, or a plate fee below its floor - which is the plates' cost (KE-HOACH 3.11.5), so a fee of 0
         * or under the cost gives part of the making away (QUYET-DINH-16-12 C6, SOAT-CODE-13 Q5). The SQL twin is
         * {@code ordering.check_quote_price_review_below_cost}.
         */
        public boolean belowCost() {
            return zone == PriceZone.BELOW_COST || (kind == Kind.PLATE_FEE && zone == PriceZone.BELOW_FLOOR);
        }
    }

    /**
     * @param dueAt       when the Sales Manager should have answered
     * @param belowCost   whether a line of it is BELOW_COST
     * @param reason      why it was rejected, or the approver's note
     * @param noteToSales whether Sales read the approver's note
     */
    record Review(UUID id, UUID quoteId, int revision, Outcome outcome, Instant submittedAt, UUID submittedBy,
                  Instant dueAt, boolean belowCost, Instant decidedAt, UUID decidedBy, String reason,
                  boolean noteToSales) {
    }

    /** Opens the quote's waiting review with its lines; there is at most one ({@code uk_quote_price_review_pending}). */
    Review open(UUID quoteId, int revision, List<Line> lines, UUID by, Instant at, Instant dueAt);

    /** The quote's review still waiting, if any. */
    Optional<Review> pending(UUID quoteId);

    /** The quote's latest review, whatever became of it. */
    Optional<Review> latest(UUID quoteId);

    /** The lines of a review at {@code stage}, in line order then break order. */
    List<Line> lines(UUID reviewId, Stage stage);

    /**
     * The figures a review was decided on: the approval's own once approved (D1), else those submitted - what Sales
     * and the Sales Manager read of it.
     */
    default List<Line> decided(Review review) {
        return lines(review.id(), review.outcome() == Outcome.APPROVED ? Stage.APPROVED : Stage.SUBMITTED);
    }

    /**
     * Approves a waiting review (D1): keeps {@code lines}, measured at the approval, as its APPROVED stage and closes it,
     * {@code below_cost} saying whether one of them is below its cost - so the reason the database asks for
     * ({@code ck_quote_price_review_below_cost_reason}) is asked by the figures of the approval day.
     */
    void approve(UUID reviewId, List<Line> lines, UUID by, Instant at, String reason, boolean noteToSales);

    /**
     * Closes a waiting review rejected or withdrawn; {@code reason} is required for {@link Outcome#REJECTED}. An approval
     * goes through {@link #approve}, which keeps the figures it was decided on.
     */
    void close(UUID reviewId, Outcome outcome, UUID by, Instant at, String reason);
}
