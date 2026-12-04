package com.stockflow.inventory.internal.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Chooses and orders the bins a received carton may be put away into (SCRUM-92; kltn-docs 05 §4.2, 06 §4.4).
 *
 * <p>Pure on purpose: the candidates come from the warehouse module and the occupancy from the stock ledger, and
 * this class knows neither, so the rule is one function of three plain inputs. {@link #fits} is the same
 * hard rule the ranking filters with, so a bin the clerk picks by hand is judged exactly as strictly as one we
 * suggest - a manual choice must not be a way round 06 BR-01 / 05 BR-03.</p>
 *
 * <p>The hard rule, in the order {@link #refusal} reports it: the carton fits the bin dimension by dimension, turned
 * on the horizontal if its item allows ({@link CartonFit}); a trial packing ({@link BinPacker}) places every carton -
 * those in the bin, those a trip holds a place for, and the new ones - with the clearance and full support the owner
 * decided on 2026-12-04, which replaced "the free volume takes the carton's": summed volume says ten 0.1 m³ cartons fit
 * a 1 m³ bin holding six even when none can be stood in it; the cartons' summed volume stays within the warehouse's
 * utilization factor of the bin's computed volume (its fill limit, 2026-12-04, C43 re-decided; a bin without a volume
 * is not limited); and the load stays within the bin's weight limit, every carton weighed full (05 BR-03, decided
 * 2026-11-05). The clearance and the factor are the warehouse's own ({@link Rule}); {@link #cause} names the step.
 * Room is never a count of units. Free volume is what the fill limit leaves; it orders the bins and is shown.</p>
 *
 * <p>The order is the one decided on 2026-11-08 (05 §4.2 step 4, 06 §4.4 step 3), which replaced the 2026-10-28
 * order "same lot, same SKU, empty, any bin, most room first":</p>
 * <ol>
 *   <li>bins with a computed volume before every bin without one (legacy levels without a clear height): those are
 *       not limited, so nothing is known about how full they are;</li>
 *   <li>the group: a bin holding the same lot, then an empty bin (open a clean bin rather than mix lots), then one
 *       holding the same SKU in another lot, then one holding other SKUs;</li>
 *   <li>within the same-lot, same-SKU and other-SKU groups, the bin with less free volume first (best fit: fill the
 *       bin already started); among empty bins, the smallest that still takes the whole rest of the lot - every
 *       carton of the lot with an open putaway task in the warehouse - first, then those that do not, the larger
 *       first (they take the most of it);</li>
 *   <li>the location code.</li>
 * </ol>
 * <p>Among bins without a volume only the group and the code order them.</p>
 *
 * <p>A bin with no weight limit is never weighed, and neither is a carton whose weight nobody recorded.</p>
 *
 * <p>A group of cartons moved together to one bin (kltn-docs 11 §4.1, docs#46) is judged carton by carton for size -
 * one carton too big for the bin excludes it - and together for room: the bin packs every carton of the group and takes
 * the sum of the known weights, or the group would be split across bins by the first carton that happens to fit. The caller decides
 * what "holds the lot" means for a group (a bin counts as same lot only if it holds every lot of the group) and passes
 * it in {@link Occupancy}; this class only reads the flags. A group of one is the single-carton rule exactly.</p>
 */
public final class PutawayRanker {

    /** Why a bin is suggested; the declaration order is the group's rank (05 §4.2 step 4, 2026-11-08). */
    public enum Reason { SAME_LOT, EMPTY, SAME_SKU, OTHER_SKU }

    /** Why a bin is not a place for the carton; what {@link #refusal} answers. */
    public enum Refusal { DOES_NOT_FIT, NO_ROOM }

    /**
     * Which step of the hard rule refused the bin, in the order they are checked; every one but {@code SIZE} answers
     * {@link Refusal#NO_ROOM}. The 3D view names it, so a clerk tells "no place for it" from "over the warehouse's
     * limit" (2026-12-04).
     */
    public enum Cause { SIZE, PACKING, FILL_LIMIT, WEIGHT }

    /**
     * How a warehouse judges room (owner decision 2026-12-04): the trial packing with its clearance, and the share of
     * a bin's computed volume its cartons may take.
     *
     * @param utilizationFactor (0, 1]; a warehouse keeps it in [0.7, 1]
     */
    public record Rule(BinPacker packer, BigDecimal utilizationFactor) {
        public Rule {
            java.util.Objects.requireNonNull(packer, "packer");
            if (utilizationFactor == null || utilizationFactor.signum() <= 0
                    || utilizationFactor.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("utilizationFactor is in (0, 1]: " + utilizationFactor);
            }
        }

        public static Rule of(int clearanceMm, BigDecimal utilizationFactor) {
            return new Rule(new BinPacker(clearanceMm), utilizationFactor);
        }

        /** What the warehouse lets its cartons take of a bin of {@code capacityM3}; null for a bin without one. */
        public BigDecimal limitOf(BigDecimal capacityM3) {
            return capacityM3 == null ? null : capacityM3.multiply(utilizationFactor);
        }
    }

    /**
     * @param size        the bin's inside, the carton must fit within it
     * @param capacityM3  the bin's computed volume; null when its level has no clear height
     * @param maxWeightKg null when the map sets none
     */
    public record Bin(String locationCode, CartonFit.Space size, BigDecimal capacityM3, BigDecimal maxWeightKg) {}

    /**
     * What a bin holds: {@code units} only to tell an empty bin, {@code volumeM3} the cartons' volumes (what the best
     * fit orders by) and {@code weightKg} their full weights; {@code cartons} each carton standing there or held for a
     * putaway trip, which the trial packing places before it judges room.
     */
    public record Occupancy(int units, BigDecimal volumeM3, BigDecimal weightKg, boolean holdsSku, boolean holdsLot,
                            List<BinPacker.Item> cartons) {
        public static final Occupancy EMPTY = new Occupancy(0, BigDecimal.ZERO, BigDecimal.ZERO, false, false);

        public Occupancy {
            cartons = List.copyOf(cartons);
        }

        /** A bin whose cartons are not listed: room is judged as if nothing stood in it. */
        public Occupancy(int units, BigDecimal volumeM3, BigDecimal weightKg, boolean holdsSku, boolean holdsLot) {
            this(units, volumeM3, weightKg, holdsSku, holdsLot, List.of());
        }
    }

    /** One carton to put away; {@code weightKg} its full weight, null when nobody recorded one. */
    public record Need(CartonFit.Carton carton, BigDecimal weightKg) {
        public static final Need UNMEASURED = new Need(CartonFit.Carton.UNMEASURED, null);
    }

    /** @param freeVolumeM3 null for a bin without a volume, which is not limited */
    public record Suggestion(String locationCode, Reason reason, BigDecimal freeVolumeM3, BigDecimal freeWeightKg) {}

    /**
     * What an empty bin should take whole (05 §4.2): for a putaway, the rest of the lot - every carton of the carton's
     * lot that has an open putaway task in the warehouse, this one included; for a move of a group of cartons (11 §4.1,
     * docs#46), the group's own total, since the group goes to one bin together. A weight nobody recorded counts as
     * nothing.
     */
    public record Lot(BigDecimal volumeM3, BigDecimal weightKg) {
        public static Lot of(Need need) {
            return of(List.of(need));
        }

        /** The group's summed volume and weight; a weight nobody recorded counts as nothing. */
        public static Lot of(List<Need> needs) {
            BigDecimal volume = BigDecimal.ZERO;
            BigDecimal weight = null;
            for (Need need : needs) {
                volume = volume.add(need.carton().volumeM3());
                if (need.weightKg() != null) {
                    weight = weight == null ? need.weightKg() : weight.add(need.weightKg());
                }
            }
            return new Lot(volume, weight);
        }
    }

    /** A suggestion with what orders it. */
    private record Ranked(Suggestion suggestion, boolean measured, boolean takesTheLot) {}

    public static final int MAX_SUGGESTIONS = 10;

    private static final Comparator<Ranked> ORDER = Comparator
            .comparing((Ranked r) -> !r.measured())
            .thenComparing(r -> r.suggestion().reason())
            .thenComparing(PutawayRanker::withinTheGroup)
            .thenComparing(r -> r.suggestion().locationCode());

    private PutawayRanker() {
    }

    /** {@link #rank(Need, Lot, List, Map)} for a carton whose lot has no other carton to put away. */
    public static List<Suggestion> rank(Rule rule, Need need, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        return rank(rule, need, Lot.of(need), bins, occupancy);
    }

    /**
     * Up to {@link #MAX_SUGGESTIONS} bins that take the carton, best first; a bin missing from {@code occupancy} is
     * empty.
     *
     * @param restOfLot what the empty bins are ranked by: the volume and weight of the lot still to put away
     */
    public static List<Suggestion> rank(Rule rule, Need need, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        return rank(rule, List.of(need), restOfLot, bins, occupancy);
    }

    /**
     * {@link #rank(Need, Lot, List, Map)} for a group of cartons moved together: a bin must take them all.
     *
     * @throws IllegalArgumentException for an empty group, which every bin would take
     */
    public static List<Suggestion> rank(Rule rule, List<Need> needs, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        requireCartons(needs);
        return bins.stream()
                .filter(bin -> refusal(rule, needs, bin, occupancy.getOrDefault(bin.locationCode(), Occupancy.EMPTY)) == null)
                .map(bin -> {
                    Suggestion s = suggest(rule, bin, occupancy.getOrDefault(bin.locationCode(), Occupancy.EMPTY));
                    return new Ranked(s, bin.capacityM3() != null, takesTheLot(s, restOfLot));
                })
                .sorted(ORDER)
                .limit(MAX_SUGGESTIONS)
                .map(Ranked::suggestion)
                .toList();
    }

    /**
     * The order inside a group of measured bins, as a number to sort ascending: the free volume for best fit; for an
     * empty bin that takes the whole lot its free volume too (the smallest first), for one that does not, the free
     * volume negated after every bin that does (the larger first). Unmeasured bins are ordered by code only.
     */
    private static BigDecimal withinTheGroup(Ranked r) {
        BigDecimal free = r.suggestion().freeVolumeM3();
        if (!r.measured()) {
            return BigDecimal.ZERO;
        }
        if (r.suggestion().reason() != Reason.EMPTY || r.takesTheLot()) {
            return free;
        }
        // After every bin that takes the lot, whatever its size: they rank by a non-negative volume below this.
        return BIG.subtract(free);
    }

    /** Larger than any bin's volume, so an empty bin that misses the lot always sorts after one that takes it. */
    private static final BigDecimal BIG = new BigDecimal("1000000000");

    private static boolean takesTheLot(Suggestion s, Lot lot) {
        boolean volume = s.freeVolumeM3() == null || lot.volumeM3() == null
                || s.freeVolumeM3().compareTo(lot.volumeM3()) >= 0;
        boolean weight = s.freeWeightKg() == null || lot.weightKg() == null
                || s.freeWeightKg().compareTo(lot.weightKg()) >= 0;
        return volume && weight;
    }

    /** The hard rule alone, for a bin the clerk chose (spec §6 step 4), by the warehouse's {@link Rule}. */
    public static boolean fits(Rule rule, Need need, Bin bin, Occupancy occupancy) {
        return refusal(rule, need, bin, occupancy) == null;
    }

    /** Why the bin does not take the carton, size first; null when it does. */
    public static Refusal refusal(Rule rule, Need need, Bin bin, Occupancy occupancy) {
        return refusal(rule, List.of(need), bin, occupancy);
    }

    /**
     * Why the bin does not take the whole group, size first; null when it does. Size is each carton's own; room is
     * the trial packing of what the bin holds and the whole group together ({@link BinPacker}, owner decision
     * 2026-12-04 - no longer the summed volume); weight is the sum of the weights that are known, and is not checked
     * at all when none is.
     *
     * @throws IllegalArgumentException for an empty group, which every bin would take
     */
    public static Refusal refusal(Rule rule, List<Need> needs, Bin bin, Occupancy occupancy) {
        return refusalOf(cause(rule, needs, bin, occupancy));
    }

    /** What a {@link Cause} answers: SIZE does not fit, every other step leaves no room; null stays null. */
    public static Refusal refusalOf(Cause cause) {
        return cause == null ? null : cause == Cause.SIZE ? Refusal.DOES_NOT_FIT : Refusal.NO_ROOM;
    }

    /**
     * Which step refuses the bin, in order: size, the trial packing with the warehouse's clearance, the fill limit
     * (what stands and is held there plus the group, against the factor's share of the bin's volume; skipped for a
     * bin without one), weight. Null when the bin takes the group.
     *
     * @throws IllegalArgumentException for an empty group, which every bin would take
     */
    public static Cause cause(Rule rule, List<Need> needs, Bin bin, Occupancy occupancy) {
        requireCartons(needs);
        for (Need need : needs) {
            if (!CartonFit.fits(need.carton(), bin.size())) {
                return Cause.SIZE;
            }
        }
        if (!rule.packer().fits(bin.size(), withIncoming(occupancy.cartons(), needs))) {
            return Cause.PACKING;
        }
        Lot total = Lot.of(needs);
        BigDecimal limit = rule.limitOf(bin.capacityM3());
        if (limit != null && occupancy.volumeM3().add(total.volumeM3()).compareTo(limit) > 0) {
            return Cause.FILL_LIMIT;
        }
        if (bin.maxWeightKg() != null && total.weightKg() != null
                && occupancy.weightKg().add(total.weightKg()).compareTo(bin.maxWeightKg()) > 0) {
            return Cause.WEIGHT;
        }
        return null;
    }

    /** The prefix of the group's cartons in a packing: they have no LPN here, only their place in the group. */
    public static final String INCOMING_REF = "incoming-";

    /** What a bin holds followed by the group, as the packer reads them. */
    public static List<BinPacker.Item> withIncoming(List<BinPacker.Item> standing, List<Need> needs) {
        List<BinPacker.Item> items = new ArrayList<>(standing);
        for (int i = 0; i < needs.size(); i++) {
            items.add(new BinPacker.Item(INCOMING_REF + i, needs.get(i).carton()));
        }
        return items;
    }

    /** An empty group fits every bin by size, volume and weight alike: an answer that means nothing, so refused. */
    private static void requireCartons(List<Need> needs) {
        if (needs == null || needs.isEmpty()) {
            throw new IllegalArgumentException("A group of cartons to place must name at least one carton");
        }
    }

    private static Suggestion suggest(Rule rule, Bin bin, Occupancy occupancy) {
        Reason reason = occupancy.holdsLot() ? Reason.SAME_LOT
                : occupancy.holdsSku() ? Reason.SAME_SKU
                : occupancy.units() == 0 ? Reason.EMPTY
                : Reason.OTHER_SKU;
        BigDecimal limit = rule.limitOf(bin.capacityM3());
        BigDecimal freeVolume = limit == null ? null : limit.subtract(occupancy.volumeM3()).max(BigDecimal.ZERO);
        BigDecimal freeWeight = bin.maxWeightKg() == null ? null : bin.maxWeightKg().subtract(occupancy.weightKg());
        return new Suggestion(bin.locationCode(), reason, freeVolume, freeWeight);
    }
}
