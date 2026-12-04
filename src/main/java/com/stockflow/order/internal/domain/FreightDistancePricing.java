package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The shipping fee of a quote's delivery batches under a {@link FreightDistancePolicy} (pricing plan 2026-12-03 section
 * 2.1; owner decisions Q1, Q3), as the customer will see it: per batch, the distance, the band, the m3 and the fee.
 *
 * <pre>
 * fee_k = roundUp( max( minimum, dropFee(band) + pricePerM3(band) x V_k + pricePerExtraKm x (d - from(band)) ), step )
 * total = sum of fee_k
 * </pre>
 *
 * <p>Per batch because each batch is one trip (plan 2.1). The extra-km part needs the distance: a band Sales chose by
 * hand (no distance could be had, plan 2.2) is priced without one, so the open band with a per-km rate cannot be chosen
 * by hand (pricing round 2 item 6), and the answer says the band was chosen by hand.</p>
 *
 * <p><b>Rounding</b> (proposed, awaiting the owner): each batch's fee is rounded up to the step on its own and the total
 * is their sum, so the batches the customer reads add up to the total; nothing before that is rounded. The distance is
 * the road distance in km to one decimal, rounded half up from Goong's metres, the figure shown and the figure priced.</p>
 *
 * <p>Pure and amounts excl. VAT: the fee line's VAT is the quote's (STANDARD rate, D31).</p>
 */
public final class FreightDistancePricing {

    private FreightDistancePricing() {
    }

    /**
     * Where the batches go: a road distance, or a band chosen by hand when there is none.
     *
     * @param km       the road distance, 0 or more, one decimal; null when there is none
     * @param bandCode the band Sales chose; only when {@code km} is null
     */
    public record Distance(BigDecimal km, String bandCode) {

        public Distance {
            if ((km == null) == (bandCode == null)) {
                throw new IllegalArgumentException("A distance is a road distance or a band chosen by hand");
            }
            if (km != null && km.signum() < 0) {
                throw new IllegalArgumentException("A road distance is 0 km or more");
            }
        }

        public static Distance road(BigDecimal km) {
            return new Distance(km, null);
        }

        public static Distance chosenBand(String code) {
            return new Distance(null, code);
        }
    }

    /**
     * One batch as priced.
     *
     * @param volumeM3       its cartons' m3
     * @param subtotal       drop + volume + extra-km, before the minimum and the rounding
     * @param minimumApplied whether the minimum fee replaced the subtotal
     * @param fee            what the batch costs, rounded up to the step
     */
    public record BatchFee(int batchNo, BigDecimal volumeM3, BigDecimal dropFee, BigDecimal volumeFee,
                           BigDecimal extraKmFee, BigDecimal subtotal, boolean minimumApplied, BigDecimal fee) {
    }

    /**
     * @param km              the distance priced; null when the band was chosen by hand
     * @param bandChosenByHand true when there was no distance and Sales chose the band
     */
    public record Estimate(int policyVersionNo, BigDecimal km, String bandCode, boolean bandChosenByHand,
                           BigDecimal minimumFee, BigDecimal roundingStep, List<BatchFee> batches, BigDecimal total) {
    }

    /**
     * @param volumes the m3 of each batch, in batch order, each more than 0
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} for a band code the policy has not
     *         ({@code bandCode})
     * @throws IllegalArgumentException for no batch or a batch of no volume
     */
    public static Estimate price(FreightDistancePolicy policy, Distance distance, List<BigDecimal> volumes) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(distance, "distance");
        if (volumes == null || volumes.isEmpty()) {
            throw new IllegalArgumentException("At least one batch");
        }
        FreightDistancePolicy.Band band;
        if (distance.km() != null) {
            band = policy.bandFor(distance.km());
        } else {
            band = policy.band(distance.bandCode()).orElseThrow(() -> SettingRefusals.invalid("bandCode",
                    "There is no band " + distance.bandCode() + " in the policy in force", "Unknown",
                    "refusal.freightPolicy.unknownBand", distance.bandCode()));
            // Pricing round 2 item 6: the open band's extra-km fee needs the km; chosen by hand it has none, and pricing
            // it without would drop that part of the fee without a word. Refused: the distance must be had.
            if (band.pricePerExtraKm() != null && band.pricePerExtraKm().signum() > 0) {
                throw SettingRefusals.invalid("bandCode", "Band " + band.code() + " charges per km beyond "
                        + band.fromKm().toPlainString() + " km: it cannot be chosen by hand, without a distance",
                        "OpenBandByHand", "refusal.freightPolicy.openBandByHand", band.code(),
                        band.fromKm().toPlainString());
            }
        }
        BigDecimal extraKmFee = band.pricePerExtraKm() == null || distance.km() == null ? BigDecimal.ZERO
                : band.pricePerExtraKm().multiply(distance.km().subtract(band.fromKm()).max(BigDecimal.ZERO));
        List<BatchFee> batches = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < volumes.size(); i++) {
            BigDecimal volume = volumes.get(i);
            if (volume == null || volume.signum() <= 0) {
                throw new IllegalArgumentException("Every batch has a volume above 0 m3");
            }
            BigDecimal volumeFee = band.pricePerM3().multiply(volume);
            BigDecimal subtotal = band.dropFee().add(volumeFee).add(extraKmFee);
            boolean minimum = subtotal.compareTo(policy.minimumFee()) < 0;
            BigDecimal fee = roundUp(minimum ? policy.minimumFee() : subtotal, policy.roundingStep());
            batches.add(new BatchFee(i + 1, volume, band.dropFee(), volumeFee, extraKmFee, subtotal, minimum, fee));
            total = total.add(fee);
        }
        return new Estimate(policy.versionNo(), distance.km(), band.code(), distance.km() == null,
                policy.minimumFee(), policy.roundingStep(), List.copyOf(batches), total);
    }

    /** The road distance priced and shown: Goong's metres in km, one decimal, half up. */
    public static BigDecimal kilometres(int metres) {
        if (metres < 0) {
            throw new IllegalArgumentException("A distance is 0 m or more");
        }
        return BigDecimal.valueOf(metres).divide(BigDecimal.valueOf(1000), 1, RoundingMode.HALF_UP);
    }

    /** {@code amount} rounded up to a multiple of {@code step}, at scale 0. */
    static BigDecimal roundUp(BigDecimal amount, BigDecimal step) {
        return amount.divide(step, 0, RoundingMode.CEILING).multiply(step).setScale(0, RoundingMode.UNNECESSARY);
    }
}
