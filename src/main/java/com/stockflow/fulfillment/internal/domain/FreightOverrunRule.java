package com.stockflow.fulfillment.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * <b>When a vehicle's price needs the Sales Manager</b> (VC-12; HOP-DONG-API §1.10): a booking whose price, excluding
 * VAT, reaches the trip's budget plus the threshold waits for an approval - "từ ngưỡng trở lên", so equality blocks:
 * {@code P × 100 ≥ B_L × (100 + t)}, an exact decimal comparison with nothing rounded. There is one level only: 21 % or
 * 80 % over needs the same single approval, there being no director in the system. Only a trip whose every carton has
 * a budget ({@link LoadFreightBudget.Status#FULL}) is checked: one with no budget (NONE) has nothing to compare with,
 * and one whose budget is incomplete (PARTIAL: orders of before the change ride along, their cartons counting 0) would
 * be compared with a budget that leaves part of the goods out - a false overrun on every mixed trip (review fix
 * 2026-12-01, coordinator). A price of 0 is never checked either.
 *
 * <p>An approval is tied to what was approved (O-11): the load, the carrier and the trip budget - which changes when the
 * goods on the vehicle change - and covers any price up to the one approved. Another carrier, other goods or a higher
 * price need a new approval; the old one stays approved, in the history. It stays usable after a booking is
 * cancelled: the same vehicle booked again at the same or a lower price was already agreed to.</p>
 *
 * <p>Pure Java, the one place the rule is written; {@code ck_freight_overrun_review_needed} states it again for the
 * reviews the database keeps.</p>
 */
public final class FreightOverrunRule {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /**
     * Where a booking's price came from: the API carrier's estimate of the planned vehicle at booking time
     * ({@code totalPrice − vatFee}), or the price the dispatcher agreed with a carrier booked by hand (O-8, excluding
     * VAT); UNAVAILABLE when an API carrier gave no price for a trip that is not checked (review fix 2026-12-01: the
     * booking still records that it was made after the change, with no price, unlike a booking of before it).
     */
    public enum PriceSource { CARRIER_ESTIMATE, DISPATCHER, UNAVAILABLE }

    /**
     * An approved review, as far as covering a booking goes.
     *
     * @param price the approved price, excluding VAT: the most a booking it covers may cost
     */
    public record Approval(UUID reviewId, UUID carrierId, BigDecimal budget, BigDecimal price) {
        public Approval {
            Objects.requireNonNull(reviewId, "reviewId");
            Objects.requireNonNull(carrierId, "carrierId");
            Objects.requireNonNull(budget, "budget");
            Objects.requireNonNull(price, "price");
        }
    }

    private FreightOverrunRule() {
    }

    /**
     * Whether booking at {@code price} needs an approval.
     *
     * @param budget           the trip's budget, {@code B_L}; ignored (may be null) unless {@code status} is FULL
     * @param thresholdPercent {@code t}, 0..100
     * @param price            excluding VAT
     */
    public static boolean needsApproval(LoadFreightBudget.Status status, BigDecimal budget,
                                        BigDecimal thresholdPercent, BigDecimal price) {
        if (status != LoadFreightBudget.Status.FULL || price == null || price.signum() <= 0) {
            return false;
        }
        Objects.requireNonNull(budget, "a checked trip has a budget");
        Objects.requireNonNull(thresholdPercent, "thresholdPercent");
        return price.multiply(HUNDRED).compareTo(budget.multiply(HUNDRED.add(thresholdPercent))) >= 0;
    }

    /** How far over the budget the price is, {@code HALF_UP} to 2 decimals; null for no budget or a budget of 0. */
    public static BigDecimal overrunPercent(BigDecimal price, BigDecimal budget) {
        if (price == null || budget == null || budget.signum() == 0) {
            return null;
        }
        return price.subtract(budget).multiply(HUNDRED).divide(budget, 2, RoundingMode.HALF_UP);
    }

    /** The price from which an approval is needed, whole VND - for display only (the rule compares exactly). */
    public static BigDecimal approvalLimit(BigDecimal budget, BigDecimal thresholdPercent) {
        if (budget == null || thresholdPercent == null) {
            return null;
        }
        return budget.multiply(HUNDRED.add(thresholdPercent)).divide(HUNDRED, 0, RoundingMode.HALF_UP);
    }

    /** Whether {@code approval} lets a booking at {@code price} with {@code carrierId} of a trip budgeted at {@code budget} through. */
    public static boolean covers(Approval approval, UUID carrierId, BigDecimal budget, BigDecimal price) {
        return approval.carrierId().equals(carrierId) && budget != null && approval.budget().compareTo(budget) == 0
                && price != null && price.compareTo(approval.price()) <= 0;
    }

    /** Of {@code approvals}, the one covering the booking - the lowest approved price that does - if any. */
    public static Optional<Approval> covering(Collection<Approval> approvals, UUID carrierId, BigDecimal budget,
                                              BigDecimal price) {
        return approvals.stream().filter(a -> covers(a, carrierId, budget, price))
                .min(Comparator.comparing(Approval::price).thenComparing(Approval::reviewId));
    }
}
