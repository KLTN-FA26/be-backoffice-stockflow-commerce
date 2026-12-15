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
 * submission, with every break as the approver saw it kept as it was - a cost or a policy changed since alters none.
 * Joins the caller's transaction; the quote's row lock serialises every write of one quote's reviews.
 */
public interface QuotePriceReviews {

    enum Outcome { PENDING, APPROVED, REJECTED, WITHDRAWN }

    /** What a review line is about: a goods break, or (B2.5) a plate fee. */
    enum Kind { GOODS, PLATE_FEE }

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

    /** The lines of a review, in line order then break order. */
    List<Line> lines(UUID reviewId);

    /**
     * Closes a waiting review; {@code reason} is required for {@link Outcome#REJECTED} and for approving one below cost;
     * {@code noteToSales}: Sales read the note.
     */
    void close(UUID reviewId, Outcome outcome, UUID by, Instant at, String reason, boolean noteToSales);

    /** Closes a waiting review, its note (if any) not shown to Sales. */
    default void close(UUID reviewId, Outcome outcome, UUID by, Instant at, String reason) {
        close(reviewId, outcome, by, at, reason, false);
    }
}
