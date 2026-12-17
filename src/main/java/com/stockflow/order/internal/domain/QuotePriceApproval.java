package com.stockflow.order.internal.domain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a price review is decided on (owner decision D1, QUYET-DINH-16-12): every break and plate fee of the quote
 * measured again against the costs, the margin policy and the plate sets in force at the moment of the decision, next
 * to what was submitted. The Sales Manager approves the quote's prices, not yesterday's figures: a cost that rose while
 * the quote waited can put a break below its cost (the approval then needs its reason, BR-Q15), one that fell can lift
 * it above its floor (the approval simply sends it, recorded as an approval all the same). The submission stays as
 * history; these figures are the ones frozen on the quote when it goes SENT and kept on the review as its APPROVED
 * stage ({@code quote_price_review_line.stage}).
 *
 * <p>Pure. The margins endpoint and the approval build it from the same measurement, so what the approver read is what
 * the approval writes.</p>
 */
public final class QuotePriceApproval {

    /** One break (or plate fee) of a review: what a submitted line and an approval line are matched by. */
    public record Key(QuotePriceReviews.Kind kind, int lineNo, Integer minCartons) {

        public static Key of(QuotePriceReviews.Line line) {
            return new Key(line.kind(), line.lineNo(), line.minCartons());
        }
    }

    /** A line measured now, with the submitted line of the same break (null on a review submitted with none). */
    public record Pair(QuotePriceReviews.Line now, QuotePriceReviews.Line submitted) {
    }

    private final List<Pair> pairs;

    private QuotePriceApproval(List<Pair> pairs) {
        this.pairs = List.copyOf(pairs);
    }

    /**
     * The figures of now beside those submitted. A quote waiting for review cannot be edited ({@link Quote}
     * {@code requireNoPriceReview}), so both name the same breaks; if they do not, the review no longer describes the
     * quote and nothing may be decided on it.
     *
     * @throws IllegalStateException when the breaks measured now are not the breaks submitted
     */
    public static QuotePriceApproval of(List<QuotePriceReviews.Line> submitted, List<QuotePriceReviews.Line> now) {
        Objects.requireNonNull(submitted, "submitted");
        Objects.requireNonNull(now, "now");
        Map<Key, QuotePriceReviews.Line> before = new LinkedHashMap<>();
        submitted.forEach(line -> before.put(Key.of(line), line));
        if (!sameBreaks(submitted, now)) {
            throw new IllegalStateException("The breaks measured now " + now.stream().map(Key::of).toList()
                    + " are not those submitted " + before.keySet());
        }
        return new QuotePriceApproval(now.stream().map(line -> new Pair(line, before.get(Key.of(line)))).toList());
    }

    /** Whether {@code now} names exactly the breaks and plate fees of {@code submitted}, each once. */
    public static boolean sameBreaks(List<QuotePriceReviews.Line> submitted, List<QuotePriceReviews.Line> now) {
        Set<Key> before = submitted.stream().map(Key::of).collect(Collectors.toSet());
        Set<Key> measured = now.stream().map(Key::of).collect(Collectors.toSet());
        return before.size() == submitted.size() && measured.size() == now.size() && measured.equals(before);
    }

    /** Every break and plate fee, the figures of now beside those submitted, in the order measured. */
    public List<Pair> pairs() {
        return pairs;
    }

    /** The figures of now: what the approval freezes on the quote and keeps as the review's APPROVED stage. */
    public List<QuotePriceReviews.Line> lines() {
        return pairs.stream().map(Pair::now).toList();
    }

    /**
     * Whether a break, or a plate fee, is below its cost now: approving needs the reason written down (BR-Q15;
     * {@link QuotePriceReviews.Line#belowCost}).
     */
    public boolean belowCost() {
        return pairs.stream().anyMatch(pair -> pair.now().belowCost());
    }

    /** Whether anything is still below its floor now; false when a cost fell enough to lift every break above it. */
    public boolean stillNeedsApproval() {
        return pairs.stream().anyMatch(pair -> pair.now().zone().needsApproval());
    }
}
