package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Sku;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Every break of a quote against its band (B2.3; ADR-0021; BR-Q10, BR-Q11, BR-Q15): the zone at each boundary, each
 * break read at its own cost break, several lines and SKUs in one picture, the breaks with no cost named, the KEEP line
 * left alone, and the band each break is sent with.
 *
 * <p>Company pair 10 % / 30 %, a cost of 1,000 a unit: floor 1,100, suggested 1,300 (step 1).</p>
 */
class QuoteFloorCheckTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final UUID ACCOUNTANT = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();

    private static PricingPolicy company(int step) {
        return new PricingPolicy(MarginPair.of("10", "30"), step, 30, 7, LocalTime.of(8, 0), 16, 8);
    }

    private static CostSheet sheet(String sku, LocalDate until, CostBreak... breaks) {
        return CostSheet.enter(UUID.randomUUID(), new CostSheet.Entry(UUID.randomUUID(), sku, UUID.randomUUID(),
                TODAY.minusDays(1), until, List.of(breaks), null, null, ACCOUNTANT, NOW.minusSeconds(86_400)));
    }

    private static CostBreak brk(int minCartons, long unitCost) {
        return new CostBreak(minCartons, BigDecimal.valueOf(unitCost));
    }

    private static CostBands bands(int step, Map<UUID, SkuMarginBand> skuBands, CostSheet... sheets) {
        Map<String, CostSheet> bySku = new java.util.HashMap<>();
        for (CostSheet s : sheets) {
            bySku.put(s.sku(), s);
        }
        return new CostBands(new MarginPolicy(company(step), Map.of(), skuBands), bySku, Map.of(), TODAY);
    }

    private static CostBands bands(CostSheet... sheets) {
        return bands(1, Map.of(), sheets);
    }

    private static QuoteLine line(int lineNo, String sku, int cartons, PriceTier... tiers) {
        return QuoteLine.carton(UUID.randomUUID(), lineNo, new Sku(sku), UUID.randomUUID(), 10, cartons,
                List.of(tiers), null, null);
    }

    private static PriceTier tier(int minCartons, long unitPrice) {
        return PriceTier.of(minCartons, BigDecimal.valueOf(unitPrice));
    }

    @ParameterizedTest(name = "{0} a unit is {1}")
    @CsvSource({
            "1301, AT_OR_ABOVE_SUGGESTED",
            "1300, AT_OR_ABOVE_SUGGESTED",
            "1299, DISCRETION",
            "1100, DISCRETION",
            "1099, BELOW_FLOOR",
            "1000, BELOW_FLOOR",
            "999, BELOW_COST",
            "1, BELOW_COST"})
    @DisplayName("At the suggested price, the floor and the cost, and one dong under each")
    void boundaries(long price, QuoteFloorCheck.Verdict verdict) {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000));

        QuoteFloorCheck.Result result = QuoteFloorCheck.of(List.of(line(1, "LY-1", 5, tier(5, price))), bands(sheet));

        QuoteFloorCheck.TierCheck checked = result.tiers().getFirst();
        assertThat(checked.verdict()).isEqualTo(verdict);
        assertThat(checked.band().floorUnitPrice()).isEqualByComparingTo("1100");
        assertThat(checked.band().suggestedUnitPrice()).isEqualByComparingTo("1300");
        assertThat(result.needsApproval()).isEqualTo(verdict == QuoteFloorCheck.Verdict.BELOW_FLOOR
                || verdict == QuoteFloorCheck.Verdict.BELOW_COST);
        assertThat(result.belowCost()).isEqualTo(verdict == QuoteFloorCheck.Verdict.BELOW_COST);
        assertThat(checked.verdict().forSales()).isNotEqualTo(QuoteFloorCheck.Verdict.BELOW_COST);
        assertThat(result.notReady()).isEmpty();
    }

    @Test
    @DisplayName("The suggested price rounds up to the step; the floor rounds up to the dong only")
    void stepRounding() {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1001));

        QuoteFloorCheck.TierCheck checked = QuoteFloorCheck.of(List.of(line(1, "LY-1", 5, tier(5, 1350))),
                bands(100, Map.of(), sheet)).tiers().getFirst();

        assertThat(checked.band().floorUnitPrice()).as("1,001 x 1.10 = 1,101.1, up").isEqualByComparingTo("1102");
        assertThat(checked.band().suggestedUnitPrice()).as("1,001 x 1.30 = 1,301.3, up to 100")
                .isEqualByComparingTo("1400");
        assertThat(checked.verdict()).isEqualTo(QuoteFloorCheck.Verdict.DISCRETION);
    }

    @Test
    @DisplayName("Each break is read at its own cost break: a tier from 50 cartons costs what 50 cartons cost")
    void severalTiers() {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000), brk(50, 800));

        QuoteFloorCheck.Result result = QuoteFloorCheck.of(List.of(line(1, "LY-1", 10, tier(10, 1200),
                tier(50, 900))), bands(sheet));

        assertThat(result.ofLine(1)).extracting(QuoteFloorCheck.TierCheck::cartons).containsExactly(10, 50);
        assertThat(result.ofLine(1)).extracting(QuoteFloorCheck.TierCheck::verdict).containsExactly(
                QuoteFloorCheck.Verdict.DISCRETION, QuoteFloorCheck.Verdict.DISCRETION);
        assertThat(result.ofLine(1).get(1).band().floorUnitPrice()).isEqualByComparingTo("880");
        assertThat(result.needsApproval()).isFalse();
    }

    @Test
    @DisplayName("Several lines and SKUs, every zone and every missing cost in one quote")
    void mixedZonesAndMissingCosts() {
        CostSheet cup = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000));
        CostSheet lid = sheet("NAP-1", TODAY.plusDays(30), brk(1, 500));
        CostSheet bag = sheet("TUI-1", TODAY.minusDays(1), brk(1, 500));
        CostSheet box = sheet("HOP-1", TODAY.plusDays(30), brk(20, 500));
        List<QuoteLine> lines = List.of(
                line(1, "LY-1", 5, tier(5, 1300)),
                line(2, "NAP-1", 5, tier(5, 540), tier(10, 400)),
                line(3, "TUI-1", 5, tier(5, 900)),
                line(4, "HOP-1", 5, tier(5, 900)),
                line(5, "COC-1", 5, tier(5, 900)),
                line(6, "LY-1", 7));

        QuoteFloorCheck.Result result = QuoteFloorCheck.of(lines, bands(cup, lid, bag, box));

        assertThat(result.tiers()).extracting(QuoteFloorCheck.TierCheck::verdict).containsExactly(
                QuoteFloorCheck.Verdict.AT_OR_ABOVE_SUGGESTED, QuoteFloorCheck.Verdict.BELOW_FLOOR,
                QuoteFloorCheck.Verdict.BELOW_COST, QuoteFloorCheck.Verdict.COST_EXPIRED,
                QuoteFloorCheck.Verdict.BELOW_LOWEST_BREAK, QuoteFloorCheck.Verdict.NO_COST,
                QuoteFloorCheck.Verdict.NOT_PRICED);
        assertThat(result.needsApproval()).isTrue();
        assertThat(result.belowCost()).isTrue();
        assertThat(result.notReady()).containsExactly(
                new QuoteFloorCheck.NotReady(3, "TUI-1", 5, CostSheet.MissingCost.COST_EXPIRED),
                new QuoteFloorCheck.NotReady(4, "HOP-1", 5, CostSheet.MissingCost.BELOW_LOWEST_BREAK),
                new QuoteFloorCheck.NotReady(5, "COC-1", 5, CostSheet.MissingCost.NO_COST));
        assertThat(result.tiers().get(6).cartons()).as("an unpriced line is read at its cartons").isEqualTo(7);
        assertThat(result.tiers().get(6).band().suggestedUnitPrice()).isEqualByComparingTo("1300");
    }

    @Test
    @DisplayName("A supplement's KEEP line is not measured; a line drafted before 4B-2 neither")
    void keepLinesAreNotChecked() {
        QuoteLine keep = line(1, "LY-1", 5, tier(5, 1)).amending(new QuoteLine.Amendment(
                QuoteLine.LineRole.KEEP, UUID.randomUUID(), 5, BigDecimal.ONE));

        assertThat(QuoteFloorCheck.measured(keep)).isFalse();
        assertThat(QuoteFloorCheck.of(List.of(keep), bands()).tiers()).isEmpty();
    }

    @Test
    @DisplayName("The band a break is sent with: the sheet, the cost break, the pair, the layer and the zone")
    void snapshots() {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000), brk(50, 800));
        SkuMarginBand band = SkuMarginBand.set(null, sheet, MarginPair.of("20", "50"),
                Map.of(50, MarginPair.of("5", "15")), "khách lớn", MANAGER, NOW, null, 0);
        QuoteLine line = line(1, "LY-1", 10, tier(10, 1250), tier(50, 900));

        QuoteFloorCheck.Result result = QuoteFloorCheck.of(List.of(line), bands(1, Map.of(sheet.id(), band), sheet));
        Map<UUID, Map<Integer, BandSnapshot>> taken = result.snapshots(NOW);

        BandSnapshot from10 = taken.get(line.id()).get(10);
        BandSnapshot from50 = taken.get(line.id()).get(50);
        assertThat(from10.costSheetId()).isEqualTo(sheet.id());
        assertThat(from10.costBreakCartons()).isEqualTo(1);
        assertThat(from10.layer()).isEqualTo(BandSnapshot.Layer.SKU);
        assertThat(from10.floorUnitPrice()).isEqualByComparingTo("1200");
        assertThat(from10.zone()).isEqualTo(PriceZone.DISCRETION);
        assertThat(from50.costBreakCartons()).isEqualTo(50);
        assertThat(from50.layer()).as("the band's own pair of the break").isEqualTo(BandSnapshot.Layer.SKU_BREAK);
        assertThat(from50.floorUnitPrice()).isEqualByComparingTo("840");
        assertThat(from50.zone()).isEqualTo(PriceZone.DISCRETION);
        assertThat(from50.takenAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("No band is taken while a break has no cost or a line no price")
    void noSnapshotWithoutABand() {
        QuoteFloorCheck.Result result = QuoteFloorCheck.of(List.of(line(1, "COC-1", 5, tier(5, 900))), bands());

        assertThatThrownBy(() -> result.snapshots(NOW)).isInstanceOf(IllegalStateException.class);
    }

    // ---- SOAT-CODE-6 #3: read where it is charged ----------------------------------------------------------------------

    @ParameterizedTest(name = "starts {0}, break from {1}, {2} cartons of the SKU: read at {3}")
    @CsvSource({
            "'1,50', 1, 10, 10",     // the charged break, read at the SKU's cartons
            "'1,50', 50, 10, 50",    // not charged: its own first carton
            "'1,50', 1, 49, 49",     // one under the next break: still the first one charged
            "'1,50', 1, 50, 1",      // at the next break: the first is no longer charged
            "'1,50', 50, 50, 50",    // the next break charged at exactly its first carton
            "'1,50', 50, 120, 120",  // above it
            "'10,50', 10, 5, 10",    // below the MOQ nothing is charged: every break at its own first carton
            "'10,50', 50, 5, 50"})
    @DisplayName("measuredAt: the charged break at the SKU's cartons, every other at its first carton")
    void measuredAt(String starts, int start, int skuCartons, int expected) {
        List<Integer> breaks = java.util.Arrays.stream(starts.split(",")).map(Integer::valueOf).toList();

        assertThat(QuoteFloorCheck.measuredAt(breaks, start, skuCartons)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} cartons: {1}")
    @CsvSource({"99, DISCRETION", "100, BELOW_COST"})
    @DisplayName("A cost that rises with cartons: the break is judged on the cost of the cartons it is charged at")
    void judgedWhereCharged(int cartons, QuoteFloorCheck.Verdict verdict) {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000), brk(100, 1200));

        QuoteFloorCheck.TierCheck checked = QuoteFloorCheck.of(List.of(line(1, "LY-1", cartons, tier(1, 1150))),
                bands(sheet)).tiers().getFirst();

        assertThat(checked.measuredAt()).isEqualTo(cartons);
        assertThat(checked.verdict()).isEqualTo(verdict);
        assertThat(checked.snapshot(NOW).costBreakCartons()).isEqualTo(cartons < 100 ? 1 : 100);
    }

    @Test
    @DisplayName("Two lines of one SKU: the charged break is picked and read at their cartons together")
    void skuCartonsOverEveryLine() {
        CostSheet sheet = sheet("LY-1", TODAY.plusDays(30), brk(1, 1000), brk(100, 1200));

        QuoteFloorCheck.Result result = QuoteFloorCheck.of(List.of(line(1, "LY-1", 60, tier(1, 1150)),
                line(2, "LY-1", 40, tier(1, 1150), tier(100, 1400))), bands(sheet));

        assertThat(result.ofLine(1).getFirst().measuredAt()).isEqualTo(100);
        assertThat(result.ofLine(1).getFirst().verdict()).isEqualTo(QuoteFloorCheck.Verdict.BELOW_COST);
        assertThat(result.ofLine(2)).extracting(QuoteFloorCheck.TierCheck::measuredAt).as("from 100 is charged")
                .containsExactly(1, 100);
        assertThat(result.ofLine(2)).extracting(QuoteFloorCheck.TierCheck::verdict).containsExactly(
                QuoteFloorCheck.Verdict.DISCRETION, QuoteFloorCheck.Verdict.DISCRETION);
        assertThat(result.belowCost()).isTrue();
    }
}
