package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The shipping fee policy by distance band x m3 (pricing plan 2026-12-03 section 2.1; owner decision Q1): bands of road
 * distance, each with a fee per drop and a price per m3, the last optionally with a price per km beyond its start; a
 * minimum fee per delivery batch; and the step each batch's fee is rounded up to. {@link FreightDistancePricing} prices
 * batches with it.
 *
 * <p><b>Bands are contiguous by construction.</b> A band is given by where it ends; it starts where the previous one
 * ended, the first at 0 km, and only the last has no end. So no list of bands can leave a gap or overlap, and the one
 * rule left to check is that the ends rise. The database states the same rule across rows
 * ({@code ck_freight_distance_policy_bands}) and the rest per row ({@code ck_freight_distance_band_*}).</p>
 *
 * <p><b>Where a boundary distance falls</b> (proposed, awaiting the owner): in the lower band - the first band is
 * [0, to], every later one (from, to] - which is how the plan writes "A &le; 10 km, B 10-20 km".</p>
 *
 * @param versionNo the saved version; 0 for a policy not saved yet
 */
public record FreightDistancePolicy(int versionNo, List<Band> bands, BigDecimal minimumFee, BigDecimal roundingStep) {

    public static final int MAX_BANDS = 10;
    public static final BigDecimal MAX_KM = BigDecimal.valueOf(2000);
    public static final BigDecimal MAX_ROUNDING_STEP = BigDecimal.valueOf(1_000_000);
    private static final Pattern CODE = Pattern.compile("[A-Z0-9]{1,10}");

    /**
     * One band.
     *
     * @param fromKm          where it starts: 0 for the first, the previous band's end otherwise
     * @param toKm            where it ends, inclusive; null for the last band only
     * @param pricePerExtraKm VND per km beyond {@code fromKm}; the last band only, optional
     */
    public record Band(String code, BigDecimal fromKm, BigDecimal toKm, BigDecimal dropFee, BigDecimal pricePerM3,
                       BigDecimal pricePerExtraKm) {

        /** Whether {@code km} falls in this band; a boundary belongs to the lower band. */
        boolean holds(BigDecimal km, boolean first) {
            boolean afterStart = first ? km.signum() >= 0 : km.compareTo(fromKm) > 0;
            return afterStart && (toKm == null || km.compareTo(toKm) <= 0);
        }
    }

    /**
     * A band as the Sales Manager writes it: where it ends, not where it starts.
     *
     * @param toKm null for the last band
     */
    public record BandSpec(String code, BigDecimal toKm, BigDecimal dropFee, BigDecimal pricePerM3,
                           BigDecimal pricePerExtraKm) {
    }

    public FreightDistancePolicy {
        Objects.requireNonNull(bands, "bands");
        bands = List.copyOf(bands);
    }

    /**
     * A new policy from the bands as written, checked whole.
     *
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} with the field at fault
     */
    public static FreightDistancePolicy of(List<BandSpec> specs, BigDecimal minimumFee, BigDecimal roundingStep) {
        if (specs == null || specs.isEmpty() || specs.size() > MAX_BANDS) {
            throw SettingRefusals.invalid("bands", "Between 1 and " + MAX_BANDS + " bands", "Size",
                    "refusal.freightPolicy.bandCount", MAX_BANDS);
        }
        List<Band> bands = new ArrayList<>();
        Set<String> codes = new HashSet<>();
        BigDecimal from = BigDecimal.ZERO.setScale(1);
        for (int i = 0; i < specs.size(); i++) {
            BandSpec spec = Objects.requireNonNull(specs.get(i), "band");
            String field = "bands[" + i + "]";
            String code = spec.code() == null ? null : spec.code().strip();
            if (code == null || !CODE.matcher(code).matches()) {
                throw SettingRefusals.invalid(field + ".code", "A band code is 1 to 10 capital letters or digits",
                        "Pattern", "refusal.freightPolicy.bandCode");
            }
            if (!codes.add(code)) {
                throw SettingRefusals.invalid(field + ".code", "Band " + code + " appears twice", "Unique",
                        "refusal.freightPolicy.bandCodeDuplicate", code);
            }
            boolean last = i == specs.size() - 1;
            BigDecimal to = spec.toKm();
            if (last != (to == null) || to != null && (to.compareTo(from) <= 0 || to.compareTo(MAX_KM) > 0
                    || to.stripTrailingZeros().scale() > 1)) {
                throw SettingRefusals.invalid(field + ".toKm", "Each band ends after the previous one, at most "
                                + MAX_KM + " km with one decimal; only the last band has no end", "Range",
                        "refusal.freightPolicy.bandEnd", MAX_KM);
            }
            BigDecimal extra = spec.pricePerExtraKm() == null ? null
                    : SettingRefusals.wholeDong(field + ".pricePerExtraKm", spec.pricePerExtraKm());
            if (extra != null && !last) {
                throw SettingRefusals.invalid(field + ".pricePerExtraKm", "Only the last band, which has no end, has a"
                        + " price per extra km", "LastBandOnly", "refusal.freightPolicy.extraKmLastOnly");
            }
            BigDecimal end = to == null ? null : to.setScale(1, RoundingMode.UNNECESSARY);
            bands.add(new Band(code, from, end, SettingRefusals.wholeDong(field + ".dropFee", spec.dropFee()),
                    SettingRefusals.wholeDong(field + ".pricePerM3", spec.pricePerM3()), extra));
            from = end;
        }
        BigDecimal minimum = SettingRefusals.wholeDong("minimumFee", minimumFee);
        BigDecimal step = SettingRefusals.wholeDong("roundingStep", roundingStep);
        if (step.signum() == 0 || step.compareTo(MAX_ROUNDING_STEP) > 0) {
            throw SettingRefusals.invalid("roundingStep", "The rounding step is a whole number of dong from 1 to "
                    + MAX_ROUNDING_STEP, "Range", "refusal.freightPolicy.roundingStep", MAX_ROUNDING_STEP);
        }
        return new FreightDistancePolicy(0, bands, minimum, step);
    }

    /**
     * Why a version is saved: required, because the versions are the change log and a change says why (plan 2.3);
     * trimmed, at most 500 characters.
     */
    public static String reason(String note) {
        String why = SettingRefusals.note(note);
        if (why == null) {
            throw SettingRefusals.invalid("note", "Say why the policy changes", "NotBlank",
                    "refusal.freightPolicy.noteRequired");
        }
        return why;
    }

    /** The band holding {@code km}; every distance of 0 or more has one, because the last band has no end. */
    public Band bandFor(BigDecimal km) {
        if (km == null || km.signum() < 0) {
            throw new IllegalArgumentException("A distance is 0 km or more");
        }
        for (int i = 0; i < bands.size(); i++) {
            if (bands.get(i).holds(km, i == 0)) {
                return bands.get(i);
            }
        }
        throw new IllegalStateException("The last band has no end, so every distance has a band");
    }

    /** The band with this code, as Sales choose it by hand when no distance could be had (plan 2.2). */
    public Optional<Band> band(String code) {
        return code == null ? Optional.empty()
                : bands.stream().filter(b -> b.code().equals(code.strip())).findFirst();
    }

    /** Whether {@code other} sets the same figures (versions aside): saving those would change nothing. */
    public boolean sameFiguresAs(FreightDistancePolicy other) {
        if (other == null || bands.size() != other.bands.size() || minimumFee.compareTo(other.minimumFee) != 0
                || roundingStep.compareTo(other.roundingStep) != 0) {
            return false;
        }
        for (int i = 0; i < bands.size(); i++) {
            Band a = bands.get(i);
            Band b = other.bands.get(i);
            if (!a.code().equals(b.code()) || !sameNumber(a.toKm(), b.toKm()) || !sameNumber(a.dropFee(), b.dropFee())
                    || !sameNumber(a.pricePerM3(), b.pricePerM3())
                    || !sameNumber(a.pricePerExtraKm(), b.pricePerExtraKm())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameNumber(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }
}
