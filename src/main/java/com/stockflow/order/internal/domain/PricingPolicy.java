package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Layer (a) of the margin policy and the settings of the cost flow (ADR-0021; THIET-KE c.1; BR-Q05): the company's
 * markup pair, the step the suggested price is rounded up to, the default validity of a cost sheet, how many days ahead
 * the Accountant hears of a sheet ending, the hour of the Sales Manager's digest, and the due times of a pricing request
 * and of a price review in working hours, and the due time of a pricing request's routing step. One row, always there ({@code ck_pricing_policy_single}); the bounds below are
 * its CHECKs ({@code ck_pricing_policy_markup}, {@code _price_step}, {@code _validity}, {@code _notice},
 * {@code _due_hours}).
 *
 * <p>{@link #changesTo} answers what a save moves, one entry per field - the rows of {@code margin_policy_change} - so a
 * save that moves nothing logs nothing.</p>
 *
 * <p>{@code routeDueHours} (V20270421000600, quote rework 18/12) is how many working hours the Production Coordinator
 * has to route a pricing request; {@code costRequestDueHours} is now the costing step's, counted from the route's lock.
 * The margin screen does not edit the routing step's hours (no screen does yet), so they are not one of {@link Field}s
 * and {@link #changesTo} never reports them: the stored value is carried, never written by a margin save.</p>
 */
public record PricingPolicy(MarginPair pair, int priceStep, int costValidityDays, int costExpiryNoticeDays,
                            LocalTime costDigestTime, int costRequestDueHours, int priceReviewDueHours,
                            int routeDueHours) {

    /** The routing step's hours of a policy that does not say: one working day, the column's default. */
    public static final int DEFAULT_ROUTE_DUE_HOURS = 8;

    /** The steps a suggested price may be rounded up to, in VND: {@code ck_pricing_policy_price_step}. */
    public static final Set<Integer> PRICE_STEPS = Set.of(1, 10, 50, 100, 500, 1000);

    /** A field of the row as the history names it ({@code margin_policy_change.field}). */
    public enum Field {
        MARKUP, SUGGESTED_PRICE_STEP, COST_VALIDITY_DAYS, COST_EXPIRY_NOTICE_DAYS, COST_DIGEST_TIME,
        COST_REQUEST_DUE_HOURS, PRICE_REVIEW_DUE_HOURS
    }

    /**
     * One field a save moves. A pair moves as a pair; any other field as a whole number - the digest's hour as minutes
     * after midnight, as the history keeps it.
     */
    public record Change(Field field, MarginPair pairBefore, MarginPair pairAfter, Integer valueBefore,
                         Integer valueAfter) {
    }

    public PricingPolicy {
        Objects.requireNonNull(pair, "pair");
        requirePriceStep(priceStep);
        between("costValidityDays", costValidityDays, 1, 365);
        between("costExpiryNoticeDays", costExpiryNoticeDays, 1, 60);
        if (costDigestTime == null) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "costDigestTime",
                    "costDigestTime is required");
        }
        costDigestTime = costDigestTime.withSecond(0).withNano(0);
        between("costRequestDueHours", costRequestDueHours, 1, 240);
        between("priceReviewDueHours", priceReviewDueHours, 1, 240);
        between("routeDueHours", routeDueHours, 1, 240);
    }

    /** A policy whose routing step takes {@value #DEFAULT_ROUTE_DUE_HOURS} working hours. */
    public PricingPolicy(MarginPair pair, int priceStep, int costValidityDays, int costExpiryNoticeDays,
                         LocalTime costDigestTime, int costRequestDueHours, int priceReviewDueHours) {
        this(pair, priceStep, costValidityDays, costExpiryNoticeDays, costDigestTime, costRequestDueHours,
                priceReviewDueHours, DEFAULT_ROUTE_DUE_HOURS);
    }

    /**
     * @throws com.stockflow.common.error.BusinessException {@code MARGIN_POLICY_INVALID} for a step not in
     *         {@link #PRICE_STEPS}
     */
    public static void requirePriceStep(int priceStep) {
        if (!PRICE_STEPS.contains(priceStep)) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, "suggestedPriceStep",
                    "The price step is one of " + PRICE_STEPS.stream().sorted().toList() + " VND");
        }
    }

    /** What saving {@code after} over this policy moves, field by field; empty when it moves nothing. */
    public List<Change> changesTo(PricingPolicy after) {
        List<Change> changes = new ArrayList<>();
        if (!pair.sameAs(after.pair)) {
            changes.add(new Change(Field.MARKUP, pair, after.pair, null, null));
        }
        value(changes, Field.SUGGESTED_PRICE_STEP, priceStep, after.priceStep);
        value(changes, Field.COST_VALIDITY_DAYS, costValidityDays, after.costValidityDays);
        value(changes, Field.COST_EXPIRY_NOTICE_DAYS, costExpiryNoticeDays, after.costExpiryNoticeDays);
        value(changes, Field.COST_DIGEST_TIME, minutes(costDigestTime), minutes(after.costDigestTime));
        value(changes, Field.COST_REQUEST_DUE_HOURS, costRequestDueHours, after.costRequestDueHours);
        value(changes, Field.PRICE_REVIEW_DUE_HOURS, priceReviewDueHours, after.priceReviewDueHours);
        return changes;
    }

    private static void value(List<Change> changes, Field field, int before, int after) {
        if (before != after) {
            changes.add(new Change(field, null, null, before, after));
        }
    }

    private static int minutes(LocalTime time) {
        return time.getHour() * 60 + time.getMinute();
    }

    private static void between(String field, int value, int min, int max) {
        if (value < min || value > max) {
            throw PricingRefusals.refused(ErrorCode.MARGIN_POLICY_INVALID, field,
                    field + " is from " + min + " to " + max);
        }
    }
}
