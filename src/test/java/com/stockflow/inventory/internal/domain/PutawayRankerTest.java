package com.stockflow.inventory.internal.domain;

import com.stockflow.inventory.internal.domain.CartonFit.Carton;
import com.stockflow.inventory.internal.domain.CartonFit.Space;
import com.stockflow.inventory.internal.domain.PutawayRanker.Bin;
import com.stockflow.inventory.internal.domain.PutawayRanker.Lot;
import com.stockflow.inventory.internal.domain.PutawayRanker.Need;
import com.stockflow.inventory.internal.domain.PutawayRanker.Occupancy;
import com.stockflow.inventory.internal.domain.PutawayRanker.Reason;
import com.stockflow.inventory.internal.domain.PutawayRanker.Cause;
import com.stockflow.inventory.internal.domain.PutawayRanker.Refusal;
import com.stockflow.inventory.internal.domain.PutawayRanker.Rule;
import com.stockflow.inventory.internal.domain.PutawayRanker.Suggestion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * kltn-docs 05 BR-03 / BR-04 and 06 §4.4 (team plan 5-4): a bin is suggested when the carton fits it dimension by
 * dimension and its free volume and load take the carton; capacity is volume, never a count of units.
 *
 * <p>The carton: 50 x 40 x 30 cm = 0.06 m³, 5 kg full. A "1 m³" bin is 1 m x 1 m x 1 m.</p>
 */
class PutawayRankerTest {

    private static final Need CARTON = new Need(new Carton(new BigDecimal("50"), new BigDecimal("40"),
            new BigDecimal("30"), true), new BigDecimal("5"));
    private static final BinPacker PACKER = new BinPacker(10);
    /** The rule of a warehouse with the defaults: 10 mm, the whole volume. */
    private static final Rule RULE = new Rule(PACKER, BigDecimal.ONE);
    private static final Space CUBE = new Space(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE);

    private static Bin bin(String code, String capacityM3) {
        return new Bin(code, CUBE, capacityM3 == null ? null : new BigDecimal(capacityM3), null);
    }

    private static Occupancy holding(String volumeM3) {
        return new Occupancy(1, new BigDecimal(volumeM3), BigDecimal.ZERO, false, false);
    }

    /** {@code n} cartons like {@link #CARTON} standing in a bin, listed for the trial packing. */
    private static Occupancy cartons(int n, String volumeM3, String weightKg) {
        List<BinPacker.Item> items = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            items.add(new BinPacker.Item("STANDING-" + i, CARTON.carton()));
        }
        return new Occupancy(n, new BigDecimal(volumeM3), new BigDecimal(weightKg), false, false, items);
    }

    /** How many cartons like {@link #CARTON} the packer stands in {@link #CUBE}. */
    private static int cubeHolds() {
        int n = 0;
        while (PACKER.fits(CUBE, cartons(n + 1, "0", "0").cartons())) {
            n++;
        }
        return n;
    }

    private static List<String> codes(List<Suggestion> s) {
        return s.stream().map(Suggestion::locationCode).toList();
    }

    @Test
    @DisplayName("BR-03 (2026-12-04): a bin that cannot pack what stands there and the carton is never suggested")
    void fullBinsAreDropped() {
        Bin bin = bin("B", "1");
        int full = cubeHolds();
        assertThat(PutawayRanker.rank(RULE, CARTON, List.of(bin), Map.of("B", cartons(full, "0.5", "0")))).isEmpty();
        assertThat(PutawayRanker.rank(RULE, CARTON, List.of(bin), Map.of("B", cartons(full - 1, "0.5", "0"))))
                .hasSize(1);
    }

    @Test
    @DisplayName("BR-03 (2026-12-04): room is the packing, not the volume - a bin with volume left but no place is full")
    void volumeLeftButNoPlace() {
        // 1.0 x 1.25 x 0.45 m holds two 60 x 60 x 40 cm cartons side by side, not three, though three are 0.432 m³.
        Need big = new Need(new Carton(new BigDecimal("60"), new BigDecimal("60"), new BigDecimal("40"), true), null);
        Bin bin = new Bin("V", new Space(BigDecimal.ONE, new BigDecimal("1.25"), new BigDecimal("0.45")),
                new BigDecimal("0.5625"), null);
        Occupancy two = new Occupancy(2, new BigDecimal("0.288"), BigDecimal.ZERO, false, false,
                List.of(new BinPacker.Item("A", big.carton()), new BinPacker.Item("B", big.carton())));
        assertThat(PutawayRanker.refusal(RULE, big, bin, two)).isEqualTo(Refusal.NO_ROOM);
        assertThat(PutawayRanker.rank(RULE, big, List.of(bin), Map.of("V", two))).isEmpty();
    }

    @Test
    @DisplayName("06 BR-01: a bin the carton does not fit is never suggested, however empty")
    void cartonMustFit() {
        Bin narrow = new Bin("N", new Space(new BigDecimal("0.35"), new BigDecimal("0.35"), BigDecimal.ONE),
                new BigDecimal("1"), null);
        assertThat(PutawayRanker.rank(RULE, CARTON, List.of(narrow), Map.of())).isEmpty();
        assertThat(PutawayRanker.refusal(RULE, CARTON, narrow, Occupancy.EMPTY)).isEqualTo(Refusal.DOES_NOT_FIT);
    }

    @Test
    @DisplayName("a bin without a volume (its level has no clear height) is unlimited")
    void nullCapacityIsUnlimited() {
        List<Suggestion> out = PutawayRanker.rank(RULE, CARTON, List.of(bin("A", null)), Map.of("A", holding("1000")));
        assertThat(out).singleElement().satisfies(s -> {
            assertThat(s.freeVolumeM3()).isNull();
            assertThat(s.freeWeightKg()).isNull();
        });
    }

    @Test
    @DisplayName("BR-03: weight is checked only when both the bin limit and the carton's weight are known")
    void weightFilterOnlyWhenBothKnown() {
        Bin light = new Bin("L", CUBE, null, new BigDecimal("10"));
        Map<String, Occupancy> occ = Map.of("L", new Occupancy(20, BigDecimal.ZERO, new BigDecimal("8"), false, false));
        assertThat(PutawayRanker.rank(RULE, CARTON, List.of(light), occ)).isEmpty();                  // 8 + 5 > 10
        assertThat(PutawayRanker.rank(RULE, new Need(CARTON.carton(), null), List.of(light), occ)).hasSize(1);
        assertThat(PutawayRanker.rank(RULE, CARTON, List.of(bin("L", null)), occ)).hasSize(1);
        assertThat(PutawayRanker.rank(RULE, new Need(CARTON.carton(), new BigDecimal("2")), List.of(light), occ))
                .singleElement().satisfies(s -> assertThat(s.freeWeightKg()).isEqualByComparingTo("2"));
    }

    private static Occupancy sameLot(String volumeM3) {
        return new Occupancy(5, new BigDecimal(volumeM3), BigDecimal.ZERO, true, true);
    }

    private static Occupancy sameSku(String volumeM3) {
        return new Occupancy(5, new BigDecimal(volumeM3), BigDecimal.ZERO, true, false);
    }

    @Test
    @DisplayName("05 §4.2 (2026-11-08): same lot, then an empty bin, then the same SKU of another lot, then other SKUs")
    void ranksSameLotThenEmptyThenSameSkuThenOther() {
        List<Bin> bins = List.of(bin("D", "1"), bin("C", "1"), bin("B", "1"), bin("A", "1"));
        Map<String, Occupancy> occ = Map.of("A", sameLot("0.1"), "C", sameSku("0.1"), "D", holding("0.1"));
        List<Suggestion> out = PutawayRanker.rank(RULE, CARTON, bins, occ);
        assertThat(codes(out)).containsExactly("A", "B", "C", "D");
        assertThat(out).extracting(Suggestion::reason)
                .containsExactly(Reason.SAME_LOT, Reason.EMPTY, Reason.SAME_SKU, Reason.OTHER_SKU);
    }

    @Test
    @DisplayName("same lot, same SKU, other SKU: the bin with less free volume first (best fit), then by code")
    void bestFitWithinTheOccupiedGroups() {
        List<Bin> bins = List.of(bin("L1", "1"), bin("L2", "1"), bin("S1", "1"), bin("S2", "1"), bin("O1", "1"),
                bin("O2", "1"), bin("O3", "1"));
        Map<String, Occupancy> occ = Map.of("L1", sameLot("0.2"), "L2", sameLot("0.7"), "S1", sameSku("0.1"),
                "S2", sameSku("0.5"), "O1", holding("0.3"), "O2", holding("0.6"), "O3", holding("0.6"));
        assertThat(codes(PutawayRanker.rank(RULE, CARTON, bins, occ)))
                .containsExactly("L2", "L1", "S2", "S1", "O2", "O3", "O1");
    }

    @Test
    @DisplayName("empty bins: the smallest that takes the whole rest of the lot first, then those that do not, larger first")
    void emptyBinsByTheRestOfTheLot() {
        // The docs' example: the lot is 3 cartons of 0.1 m³; empty bins of 0.8 and 1.5 take it, 0.25 and 0.2 do not.
        List<Bin> bins = List.of(bin("B04", "1.5"), bin("B05", "0.2"), bin("B03", "0.8"), bin("B06", "0.25"));
        PutawayRanker.Lot lot = new PutawayRanker.Lot(new BigDecimal("0.3"), new BigDecimal("15"));
        assertThat(codes(PutawayRanker.rank(RULE, CARTON, lot, bins, Map.of())))
                .containsExactly("B03", "B04", "B06", "B05");
    }

    @Test
    @DisplayName("an empty bin that takes the lot's volume but not its weight does not take the lot")
    void theLotsWeightCounts() {
        Bin light = new Bin("LIGHT", CUBE, new BigDecimal("0.5"), new BigDecimal("10"));
        Bin strong = new Bin("STRONG", CUBE, new BigDecimal("0.9"), new BigDecimal("100"));
        PutawayRanker.Lot lot = new PutawayRanker.Lot(new BigDecimal("0.3"), new BigDecimal("15"));
        assertThat(codes(PutawayRanker.rank(RULE, CARTON, lot, List.of(light, strong), Map.of())))
                .containsExactly("STRONG", "LIGHT");
    }

    @Test
    @DisplayName("06 §4.4: a bin without a volume ranks after EVERY measured bin, whatever its group; among them group, then code")
    void unmeasuredAfterEveryMeasuredBin() {
        List<Bin> bins = List.of(bin("U2", null), bin("U1", null), bin("U3", null), bin("M1", "1"), bin("M2", "1"));
        Map<String, Occupancy> occ = Map.of("U1", sameLot("5"), "U3", sameLot("1"), "M1", holding("0.1"),
                "M2", sameSku("0.2"));
        List<Suggestion> out = PutawayRanker.rank(RULE, CARTON, bins, occ);
        assertThat(codes(out)).containsExactly("M2", "M1", "U1", "U3", "U2");
        assertThat(out.get(2).reason()).isEqualTo(Reason.SAME_LOT);
    }

    @Test
    void atMostTen() {
        List<Bin> bins = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            bins.add(bin(String.format("B%02d", i), null));
        }
        assertThat(PutawayRanker.rank(RULE, CARTON, bins, Map.of())).hasSize(PutawayRanker.MAX_SUGGESTIONS).hasSize(10);
    }

    @Test
    @DisplayName("fits says what the filter says, and refusal names size before room")
    void fitsMatchesTheFilter() {
        Bin bin = new Bin("X", CUBE, BigDecimal.ONE, new BigDecimal("50"));
        int full = cubeHolds();
        for (int standing : new int[] {0, full - 1, full}) {
            for (String weight : new String[] {"0", "44", "45", "46"}) {
                Occupancy occ = cartons(standing, "0.5", weight);
                assertThat(PutawayRanker.fits(RULE, CARTON, bin, occ))
                        .isEqualTo(!PutawayRanker.rank(RULE, CARTON, List.of(bin), Map.of("X", occ)).isEmpty());
            }
        }
        assertThat(PutawayRanker.refusal(RULE, CARTON, bin, cartons(full - 1, "0.5", "45"))).isNull();
        assertThat(PutawayRanker.refusal(RULE, CARTON, bin, cartons(full, "0.5", "0"))).isEqualTo(Refusal.NO_ROOM);
        assertThat(PutawayRanker.refusal(RULE, CARTON, bin,
                new Occupancy(1, BigDecimal.ZERO, new BigDecimal("46"), false, false))).isEqualTo(Refusal.NO_ROOM);
        Bin tooLow = new Bin("T", new Space(BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.29")), BigDecimal.ONE,
                null);
        assertThat(PutawayRanker.refusal(RULE, CARTON, tooLow, holding("0.999"))).isEqualTo(Refusal.DOES_NOT_FIT);
    }

    @Test
    @DisplayName("a carton nobody measured takes no volume and is not judged by size")
    void unmeasuredCarton() {
        assertThat(PutawayRanker.fits(RULE, Need.UNMEASURED, bin("B", "1"), holding("1"))).isTrue();
    }

    private static final Need BIG = new Need(new Carton(new BigDecimal("120"), new BigDecimal("40"),
            new BigDecimal("30"), true), new BigDecimal("5"));

    private static List<Need> three() {
        return List.of(CARTON, CARTON, CARTON);
    }

    @Test
    @DisplayName("11 §4.1: one carton of the group too big for the bin excludes the bin")
    void oneCartonTooBigExcludesTheBin() {
        List<Need> group = List.of(CARTON, BIG);
        Bin bin = bin("B", "1");
        assertThat(PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin), Map.of())).isEmpty();
        assertThat(PutawayRanker.refusal(RULE, group, bin, Occupancy.EMPTY)).isEqualTo(Refusal.DOES_NOT_FIT);
    }

    @Test
    @DisplayName("11 §4.1: the whole group must pack with what stands there")
    void summedVolumeOverFreeRoomExcludesTheBin() {
        List<Need> group = three();
        Bin bin = bin("B", "1");
        int full = cubeHolds();
        assertThat(PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin),
                Map.of("B", cartons(full - 2, "0.82", "0")))).isEmpty();
        assertThat(PutawayRanker.refusal(RULE, group, bin, cartons(full - 2, "0.82", "0")))
                .isEqualTo(Refusal.NO_ROOM);
        List<Suggestion> out = PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin),
                Map.of("B", cartons(full - 3, "0.82", "0")));
        assertThat(out).singleElement().satisfies(s ->
                assertThat(s.freeVolumeM3()).isEqualByComparingTo("0.18"));
    }

    @Test
    @DisplayName("11 §4.1: the group's summed weight must stay within the bin's limit")
    void summedWeightOverLimitExcludesTheBin() {
        List<Need> group = three();
        Bin bin = new Bin("W", CUBE, null, new BigDecimal("20"));
        Map<String, Occupancy> heavy = Map.of("W", new Occupancy(1, BigDecimal.ZERO, new BigDecimal("6"), false, false));
        Map<String, Occupancy> light = Map.of("W", new Occupancy(1, BigDecimal.ZERO, new BigDecimal("5"), false, false));
        assertThat(PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin), heavy)).isEmpty();
        assertThat(PutawayRanker.refusal(RULE, group, bin, heavy.get("W"))).isEqualTo(Refusal.NO_ROOM);
        assertThat(PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin), light)).hasSize(1);
    }

    @Test
    @DisplayName("docs#46: a bin that does not hold every lot of the group is SAME_SKU, not SAME_LOT")
    void mixedLotsAreNotSameLot() {
        List<Need> group = three();
        Occupancy occ = new Occupancy(1, new BigDecimal("0.1"), BigDecimal.ZERO, true, false);
        assertThat(PutawayRanker.rank(RULE, group, Lot.of(group), List.of(bin("B", "1")), Map.of("B", occ)))
                .singleElement().satisfies(s -> assertThat(s.reason()).isEqualTo(Reason.SAME_SKU));
    }

    @Test
    @DisplayName("a group of one ranks exactly as the single carton, and an unweighed carton is never weighed")
    void aGroupOfOneRanksAsTheSingleCarton() {
        List<Bin> bins = List.of(bin("A", "1"), bin("B", "0.5"), bin("C", null), bin("D", "1"), bin("E", "0.2"));
        Map<String, Occupancy> occ = Map.of(
                "A", new Occupancy(2, new BigDecimal("0.3"), BigDecimal.ZERO, true, true),
                "B", holding("0.2"),
                "C", new Occupancy(3, new BigDecimal("5"), BigDecimal.ZERO, true, false),
                "D", new Occupancy(1, new BigDecimal("0.1"), BigDecimal.ZERO, false, false),
                "E", holding("0.15"));
        assertThat(PutawayRanker.rank(RULE, List.of(CARTON), Lot.of(CARTON), bins, occ))
                .isEqualTo(PutawayRanker.rank(RULE, CARTON, Lot.of(CARTON), bins, occ));

        Need unweighed = new Need(CARTON.carton(), null);
        Bin limited = new Bin("L", CUBE, null, new BigDecimal("10"));
        Map<String, Occupancy> over = Map.of("L", new Occupancy(20, BigDecimal.ZERO, new BigDecimal("12"), false, false));
        assertThat(PutawayRanker.rank(RULE, List.of(unweighed), Lot.of(unweighed), List.of(limited), over)).hasSize(1);
        assertThat(PutawayRanker.rank(RULE, unweighed, Lot.of(unweighed), List.of(limited), over)).hasSize(1);
        assertThat(PutawayRanker.refusal(RULE, List.of(unweighed), limited, over.get("L"))).isNull();
    }

    @Test
    @DisplayName("11 §4.1: empty bins are ranked by what takes the group's total, those that do not are excluded")
    void emptyBinsRankedByTheGroupTotal() {
        List<Need> group = three();
        // S packs one carton, M exactly three side by side (10 mm apart), L is the 1 m cube.
        List<Bin> bins = List.of(
                new Bin("S", new Space(new BigDecimal("0.42"), new BigDecimal("0.52"), new BigDecimal("0.3")),
                        new BigDecimal("0.0655"), null),
                new Bin("M", new Space(new BigDecimal("1.27"), new BigDecimal("0.52"), new BigDecimal("0.3")),
                        new BigDecimal("0.198"), null),
                bin("L", "1"));
        assertThat(codes(PutawayRanker.rank(RULE, group, Lot.of(group), bins, Map.of()))).containsExactly("M", "L");
    }

    @Test
    @DisplayName("an empty group is refused: every bin would take it")
    void anEmptyGroupIsRefused() {
        List<Bin> bins = List.of(bin("B1", "1"));
        assertThatThrownBy(() -> PutawayRanker.rank(RULE, List.of(), Lot.of(CARTON), bins, Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one carton");
        assertThatThrownBy(() -> PutawayRanker.refusal(RULE, List.of(), bins.get(0), Occupancy.EMPTY))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one carton");
    }

    // ---- the warehouse's fill limit and clearance (owner decision 2026-12-04, C43 re-decided) ---------------------

    @Test
    @DisplayName("05 BR-03 (2026-12-04): a bin the packing would take is refused past the warehouse's fill limit")
    void fillLimitRefusesWhatThePackingWouldTake() {
        Bin bin = bin("F", "1");
        Occupancy occupied = holding("0.80");
        Rule eightyFive = new Rule(PACKER, new BigDecimal("0.85"));

        assertThat(PutawayRanker.cause(eightyFive, List.of(CARTON), bin, occupied)).isEqualTo(Cause.FILL_LIMIT);
        assertThat(PutawayRanker.refusal(eightyFive, CARTON, bin, occupied)).isEqualTo(Refusal.NO_ROOM);
        assertThat(PutawayRanker.rank(eightyFive, CARTON, List.of(bin), Map.of("F", occupied))).isEmpty();
        assertThat(PutawayRanker.cause(RULE, List.of(CARTON), bin, occupied)).as("0.86 of 1 at 100%").isNull();
    }

    @Test
    @DisplayName("a bin without a volume is not limited by the factor either")
    void noVolumeNoFillLimit() {
        Rule seventy = new Rule(PACKER, new BigDecimal("0.7"));
        assertThat(PutawayRanker.cause(seventy, List.of(CARTON), bin("N", null), holding("1000"))).isNull();
    }

    @Test
    @DisplayName("11 §4.1: a group is summed against the fill limit")
    void groupSumsAgainstTheLimit() {
        Rule ninety = new Rule(PACKER, new BigDecimal("0.9"));
        Bin bin = bin("G", "1");
        assertThat(PutawayRanker.cause(ninety, List.of(CARTON, CARTON), bin, holding("0.80")))
                .as("0.80 + 0.12 > 0.9").isEqualTo(Cause.FILL_LIMIT);
        assertThat(PutawayRanker.cause(ninety, List.of(CARTON), bin, holding("0.80"))).as("0.86").isNull();
    }

    @Test
    @DisplayName("the free volume shown and ranked is what the limit leaves, never below 0")
    void freeVolumeIsWhatTheLimitLeaves() {
        Rule eighty = new Rule(PACKER, new BigDecimal("0.8"));
        assertThat(PutawayRanker.rank(eighty, CARTON, List.of(bin("A", "1")), Map.of("A", holding("0.5"))))
                .singleElement().satisfies(s -> assertThat(s.freeVolumeM3()).isEqualByComparingTo("0.3"));
        assertThat(PutawayRanker.rank(eighty, Need.UNMEASURED, List.of(bin("B", "1")), Map.of("B", holding("0.9"))))
                .as("a legacy bin already past the limit; an unmeasured carton adds nothing").isEmpty();
        assertThat(PutawayRanker.rank(new Rule(PACKER, BigDecimal.ONE), Need.UNMEASURED, List.of(bin("C", "1")),
                Map.of("C", holding("1.2")))).as("over the whole volume: refused, not a negative free volume")
                .isEmpty();
    }

    @Test
    @DisplayName("the clearance is the warehouse's: 0.48 m of carton packs a 0.5 m bin at 10 mm, not at 20 mm")
    void clearanceIsTheWarehouses() {
        Need narrow = new Need(new Carton(new BigDecimal("48"), new BigDecimal("48"), new BigDecimal("30"), true), null);
        Bin bin = new Bin("W", new Space(new BigDecimal("0.5"), new BigDecimal("0.5"), BigDecimal.ONE),
                new BigDecimal("0.25"), null);
        assertThat(PutawayRanker.cause(Rule.of(10, BigDecimal.ONE), List.of(narrow), bin, Occupancy.EMPTY)).isNull();
        assertThat(PutawayRanker.cause(Rule.of(20, BigDecimal.ONE), List.of(narrow), bin, Occupancy.EMPTY))
                .isEqualTo(Cause.PACKING);
        assertThat(PutawayRanker.cause(RULE, List.of(new Need(new Carton(new BigDecimal("60"), new BigDecimal("60"),
                new BigDecimal("30"), true), null)), bin, Occupancy.EMPTY)).isEqualTo(Cause.SIZE);
    }
}
