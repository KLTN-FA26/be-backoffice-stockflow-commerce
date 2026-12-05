package com.stockflow.inventory.internal.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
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
 * a 1 m³ bin holding six even when none can be stood in it; and the load stays within the bin's weight limit, every
 * carton weighed full (05 BR-03, decided 2026-11-05). Room is never a count of units. Free volume is still worked out,
 * but only to order the bins and to show them.</p>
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
 *       first (they take the most of it). "Takes the whole rest" is judged as room is: the free volume and weight
 *       take the lot's, and a trial packing places every carton of it ({@link #takesTheLot}) - the summed volume
 *       alone said a 1 m³ bin takes ten 0.1 m³ cartons it holds six of, and the lot was split after all;</li>
 *   <li>the shorter walk from where the cartons stand to the bin ({@link Walk}): it only parts bins the rules above
 *       leave equal - typically identical empty bins - so it changes no rule of 05 BR-05, it only stops the location
 *       code from sending the worker to the far end of the floor;</li>
 *   <li>the location code.</li>
 * </ol>
 * <p>Among bins without a volume only the group, the walk and the code order them.</p>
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
     * nothing. {@code cartons} are what the trial packing places to tell whether a bin takes the lot whole.
     */
    public record Lot(BigDecimal volumeM3, BigDecimal weightKg, List<CartonFit.Carton> cartons) {

        public Lot {
            cartons = List.copyOf(cartons);
        }

        /** A lot whose cartons are not listed: whether a bin takes it is judged by volume and weight alone. */
        public Lot(BigDecimal volumeM3, BigDecimal weightKg) {
            this(volumeM3, weightKg, List.of());
        }

        public static Lot of(Need need) {
            return of(List.of(need));
        }

        /** The group's summed volume and weight, and its cartons; a weight nobody recorded counts as nothing. */
        public static Lot of(Collection<Need> needs) {
            BigDecimal volume = BigDecimal.ZERO;
            BigDecimal weight = null;
            List<CartonFit.Carton> cartons = new ArrayList<>(needs.size());
            for (Need need : needs) {
                volume = volume.add(need.carton().volumeM3());
                if (need.weightKg() != null) {
                    weight = weight == null ? need.weightKg() : weight.add(need.weightKg());
                }
                cartons.add(need.carton());
            }
            return new Lot(volume, weight, cartons);
        }
    }

    /**
     * How far a person walks from where the cartons stand to a bin, in metres; {@link Double#POSITIVE_INFINITY} when
     * the map cannot tell, which sorts after every known walk. Only parts bins the rest of the order leaves equal.
     */
    @FunctionalInterface
    public interface Walk {

        /** No map: every bin equally far, so the location code decides as before. */
        Walk UNKNOWN = locationCode -> Double.POSITIVE_INFINITY;

        double toBin(String locationCode);
    }

    /** A suggestion with what orders it. */
    private record Ranked(Suggestion suggestion, boolean measured, boolean takesTheLot, double walk) {}

    public static final int MAX_SUGGESTIONS = 10;

    private static final Comparator<Ranked> ORDER = Comparator
            .comparing((Ranked r) -> !r.measured())
            .thenComparing(r -> r.suggestion().reason())
            .thenComparing(PutawayRanker::withinTheGroup)
            .thenComparingDouble(Ranked::walk)
            .thenComparing(r -> r.suggestion().locationCode());

    private PutawayRanker() {
    }

    /** {@link #rank(BinPacker, Need, Lot, List, Map)} for a carton whose lot has no other carton to put away. */
    public static List<Suggestion> rank(BinPacker packer, Need need, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        return rank(packer, need, Lot.of(need), bins, occupancy);
    }

    /** {@link #rank(BinPacker, Need, Lot, List, Map, Walk)} with no map: equal bins are parted by their code. */
    public static List<Suggestion> rank(BinPacker packer, Need need, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        return rank(packer, need, restOfLot, bins, occupancy, Walk.UNKNOWN);
    }

    /**
     * Up to {@link #MAX_SUGGESTIONS} bins that take the carton, best first; a bin missing from {@code occupancy} is
     * empty.
     *
     * @param restOfLot what the empty bins are ranked by: the lot still to put away, its cartons and their totals
     * @param walk      how far each bin is from where the carton stands
     */
    public static List<Suggestion> rank(BinPacker packer, Need need, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy, Walk walk) {
        return rank(packer, List.of(need), restOfLot, bins, occupancy, walk);
    }

    /** {@link #rank(BinPacker, List, Lot, List, Map, Walk)} with no map. */
    public static List<Suggestion> rank(BinPacker packer, List<Need> needs, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy) {
        return rank(packer, needs, restOfLot, bins, occupancy, Walk.UNKNOWN);
    }

    /**
     * {@link #rank(BinPacker, Need, Lot, List, Map, Walk)} for a group of cartons moved together: a bin must take
     * them all.
     *
     * @throws IllegalArgumentException for an empty group, which every bin would take
     */
    public static List<Suggestion> rank(BinPacker packer, List<Need> needs, Lot restOfLot, List<Bin> bins,
                                        Map<String, Occupancy> occupancy, Walk walk) {
        requireCartons(needs);
        // A move's lot is its own group (11 §4.1): every bin left after the filter has already packed exactly it.
        BinPacker lotPacker = restOfLot.cartons().equals(needs.stream().map(Need::carton).toList()) ? null : packer;
        return bins.stream()
                .filter(bin -> refusal(packer, needs, bin, occupancy.getOrDefault(bin.locationCode(), Occupancy.EMPTY)) == null)
                .map(bin -> {
                    Occupancy occupied = occupancy.getOrDefault(bin.locationCode(), Occupancy.EMPTY);
                    Suggestion s = suggest(bin, occupied);
                    boolean measured = bin.capacityM3() != null;
                    // Only an empty measured bin is ordered by whether it takes the lot: pack it for those alone.
                    boolean takesTheLot = measured && s.reason() == Reason.EMPTY
                            && takesTheLot(lotPacker, bin, occupied, s, restOfLot);
                    return new Ranked(s, measured, takesTheLot, walk.toBin(bin.locationCode()));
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

    /**
     * Whether the bin takes the whole rest of the lot, judged as room is (owner decision 2026-12-04): its free volume
     * and weight take the lot's - cheap, and a packing could not beat the volume anyway - and then a trial packing
     * places every carton of the lot beside what the bin holds. A lot whose cartons are not listed, or a null
     * {@code packer} (the lot is the group the bin was already packed with), is judged by volume and weight alone.
     */
    private static boolean takesTheLot(BinPacker packer, Bin bin, Occupancy occupancy, Suggestion s, Lot lot) {
        boolean volume = s.freeVolumeM3() == null || lot.volumeM3() == null
                || s.freeVolumeM3().compareTo(lot.volumeM3()) >= 0;
        boolean weight = s.freeWeightKg() == null || lot.weightKg() == null
                || s.freeWeightKg().compareTo(lot.weightKg()) >= 0;
        if (!volume || !weight) {
            return false;
        }
        if (packer == null || lot.cartons().isEmpty()) {
            return true;
        }
        List<BinPacker.Item> items = new ArrayList<>(occupancy.cartons());
        for (int i = 0; i < lot.cartons().size(); i++) {
            items.add(new BinPacker.Item(LOT_REF + i, lot.cartons().get(i)));
        }
        return packer.fits(bin.size(), items);
    }

    /** The prefix of the lot's cartons in the packing that tells whether an empty bin takes the lot. */
    private static final String LOT_REF = "lot-";

    /** The hard rule alone, for a bin the clerk chose (spec §6 step 4). */
    public static boolean fits(BinPacker packer, Need need, Bin bin, Occupancy occupancy) {
        return refusal(packer, need, bin, occupancy) == null;
    }

    /** Why the bin does not take the carton, size first; null when it does. */
    public static Refusal refusal(BinPacker packer, Need need, Bin bin, Occupancy occupancy) {
        return refusal(packer, List.of(need), bin, occupancy);
    }

    /**
     * Why the bin does not take the whole group, size first; null when it does. Size is each carton's own; room is
     * the trial packing of what the bin holds and the whole group together ({@link BinPacker}, owner decision
     * 2026-12-04 - no longer the summed volume); weight is the sum of the weights that are known, and is not checked
     * at all when none is.
     *
     * @throws IllegalArgumentException for an empty group, which every bin would take
     */
    public static Refusal refusal(BinPacker packer, List<Need> needs, Bin bin, Occupancy occupancy) {
        requireCartons(needs);
        for (Need need : needs) {
            if (!CartonFit.fits(need.carton(), bin.size())) {
                return Refusal.DOES_NOT_FIT;
            }
        }
        if (!packer.fits(bin.size(), withIncoming(occupancy.cartons(), needs))) {
            return Refusal.NO_ROOM;
        }
        Lot total = Lot.of(needs);
        if (bin.maxWeightKg() != null && total.weightKg() != null
                && occupancy.weightKg().add(total.weightKg()).compareTo(bin.maxWeightKg()) > 0) {
            return Refusal.NO_ROOM;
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

    private static Suggestion suggest(Bin bin, Occupancy occupancy) {
        Reason reason = occupancy.holdsLot() ? Reason.SAME_LOT
                : occupancy.holdsSku() ? Reason.SAME_SKU
                : occupancy.units() == 0 ? Reason.EMPTY
                : Reason.OTHER_SKU;
        BigDecimal freeVolume = bin.capacityM3() == null ? null : bin.capacityM3().subtract(occupancy.volumeM3());
        BigDecimal freeWeight = bin.maxWeightKg() == null ? null : bin.maxWeightKg().subtract(occupancy.weightKg());
        return new Suggestion(bin.locationCode(), reason, freeVolume, freeWeight);
    }
}
