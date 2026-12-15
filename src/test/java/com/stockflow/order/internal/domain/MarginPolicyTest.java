package com.stockflow.order.internal.domain;

import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.order.internal.domain.CostSheetTest.brk;
import static com.stockflow.order.internal.domain.CostSheetTest.refused;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The three layers (ADR-0021; BR-Q05, BR-Q06): the band's pair of the break, then the band's pair, then the ACTIVE
 * type's pair, then the company's; a band per sheet with a reason; the settings and what a save moves.
 */
class MarginPolicyTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID TYPE = UUID.randomUUID();

    private static PricingPolicy company(String min, String target, int step) {
        return new PricingPolicy(MarginPair.of(min, target), step, 30, 7, LocalTime.of(8, 0), 16, 8);
    }

    @Test
    @DisplayName("The most specific layer wins; an INACTIVE type's pair does not apply")
    void layers() {
        CostSheet sheet = CostSheetTest.sheet(brk(1, 1000), brk(50, 900));
        SkuMarginBand band = SkuMarginBand.set(null, sheet, MarginPair.of("20", "50"),
                Map.of(50, MarginPair.of("5", "15")), "khách lớn", MANAGER, NOW, null, 0);
        MarginPolicy.PrintProductTypeRef active = new MarginPolicy.PrintProductTypeRef(TYPE, true);
        MarginPolicy.PrintProductTypeRef inactive = new MarginPolicy.PrintProductTypeRef(TYPE, false);
        MarginPolicy.PrintProductTypeRef other = new MarginPolicy.PrintProductTypeRef(UUID.randomUUID(), true);
        MarginPolicy policy = new MarginPolicy(company("10", "30", 1), Map.of(TYPE, MarginPair.of("15", "40")),
                Map.of(sheet.id(), band));

        assertThat(policy.resolve(sheet.id(), 50, active)).isEqualTo(
                new MarginPolicy.Resolved(MarginPair.of("5", "15"), MarginLayer.SKU));
        assertThat(policy.resolve(sheet.id(), 1, active)).isEqualTo(
                new MarginPolicy.Resolved(MarginPair.of("20", "50"), MarginLayer.SKU));
        assertThat(policy.resolve(UUID.randomUUID(), 1, active)).isEqualTo(
                new MarginPolicy.Resolved(MarginPair.of("15", "40"), MarginLayer.PRODUCT_TYPE));
        assertThat(policy.resolve(UUID.randomUUID(), 1, inactive).layer()).isEqualTo(MarginLayer.DEFAULT);
        assertThat(policy.resolve(UUID.randomUUID(), 1, other).layer()).as("a type without a pair")
                .isEqualTo(MarginLayer.DEFAULT);
        assertThat(policy.resolve(null, 1, null)).isEqualTo(
                new MarginPolicy.Resolved(MarginPair.of("10", "30"), MarginLayer.DEFAULT));
        assertThat(policy.band(sheet.id(), brk(50, 900), active).floorUnitPrice()).isEqualByComparingTo("945");
    }

    @Test
    @DisplayName("A change measured on a copy: the picture it came from is untouched")
    void unsavedChanges() {
        CostSheet sheet = CostSheetTest.sheet(brk(1, 1000));
        MarginPolicy.PrintProductTypeRef type = new MarginPolicy.PrintProductTypeRef(TYPE, true);
        MarginPolicy policy = new MarginPolicy(company("10", "30", 1), Map.of(), Map.of());

        MarginPolicy withType = policy.withProductType(TYPE, MarginPair.of("15", "40"));
        MarginPolicy withBand = withType.withBand(sheet.id(), SkuMarginBand.set(null, sheet,
                MarginPair.of("2", "4"), Map.of(), "thử", MANAGER, NOW, null, 0));
        MarginPolicy wider = policy.withCompany(company("10", "30", 1000));

        assertThat(policy.resolve(sheet.id(), 1, type).layer()).isEqualTo(MarginLayer.DEFAULT);
        assertThat(withType.resolve(sheet.id(), 1, type).layer()).isEqualTo(MarginLayer.PRODUCT_TYPE);
        assertThat(withBand.resolve(sheet.id(), 1, type).layer()).isEqualTo(MarginLayer.SKU);
        assertThat(withBand.withBand(sheet.id(), null).resolve(sheet.id(), 1, type).layer())
                .isEqualTo(MarginLayer.PRODUCT_TYPE);
        assertThat(withType.withProductType(TYPE, null).resolve(sheet.id(), 1, type).layer())
                .isEqualTo(MarginLayer.DEFAULT);
        assertThat(wider.band(sheet.id(), brk(1, 1000), type).suggestedUnitPrice()).isEqualByComparingTo("2000");
    }

    @Test
    @DisplayName("A SKU band: a reason, pairs only for the sheet's breaks, only on a sheet in force")
    void skuBand() {
        CostSheet sheet = CostSheetTest.sheet(brk(1, 1000), brk(50, 900));

        refused(() -> SkuMarginBand.set(null, sheet, MarginPair.of("1", "2"), Map.of(), "  ", MANAGER, NOW, null, 0),
                ErrorCode.MARGIN_OVERRIDE_REASON_REQUIRED, "reason");
        refused(() -> SkuMarginBand.set(null, sheet, MarginPair.of("1", "2"), Map.of(10, MarginPair.of("1", "2")),
                "lý do", MANAGER, NOW, null, 0), ErrorCode.MARGIN_POLICY_INVALID, "breaks.minCartons");
        CostSheet newer = CostSheetTest.sheet(brk(1, 1100), brk(100, 950));
        SkuMarginBand band = SkuMarginBand.set(UUID.randomUUID(), sheet, MarginPair.of("20", "50"),
                Map.of(1, MarginPair.of("25", "55"), 50, MarginPair.of("5", "15")), "khách lớn", MANAGER, NOW, null, 0);
        sheet.supersede(newer, NOW);
        assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(
                com.stockflow.common.error.BusinessException.class,
                () -> SkuMarginBand.set(null, sheet, MarginPair.of("1", "2"), Map.of(), "x", MANAGER, NOW, null, 0))
                .errorCode()).isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);

        SkuMarginBand kept = band.keptOn(UUID.randomUUID(), newer, sheet, "Giữ khung bảng trước", MANAGER, NOW);
        assertThat(kept.costSheetId()).isEqualTo(newer.id());
        assertThat(kept.keptFromBandId()).isEqualTo(band.id());
        assertThat(kept.pair()).isEqualTo(band.pair());
        assertThat(kept.breakPairs()).as("only the breaks the new sheet has").containsOnlyKeys(1);
        refused(() -> band.keptOn(UUID.randomUUID(), CostSheetTest.sheet(brk(1, 1)), sheet, "x", MANAGER, NOW),
                ErrorCode.MARGIN_POLICY_INVALID, "keptFromOverrideId");
        refused(() -> band.keptOn(UUID.randomUUID(), newer, sheet, null, MANAGER, NOW),
                ErrorCode.MARGIN_OVERRIDE_REASON_REQUIRED, "reason");
    }

    @Test
    @DisplayName("The bands of a set of SKUs read a tier's cost, then its pair, then the rounding")
    void costBands() {
        CostSheet sheet = CostSheetTest.sheet(TODAY, TODAY.plusDays(5), NOW, brk(10, 1000), brk(50, 900));
        MarginPolicy policy = new MarginPolicy(company("10", "30", 50), Map.of(TYPE, MarginPair.of("15", "40")),
                Map.of());
        CostBands bands = new CostBands(policy, Map.of("LY-1", sheet),
                Map.of("LY-1", new MarginPolicy.PrintProductTypeRef(TYPE, true)), TODAY);

        CostBands.Reading tier = bands.read("LY-1", 60);
        assertThat(tier.priced()).isTrue();
        assertThat(tier.band().unitCost()).isEqualByComparingTo("900");
        assertThat(tier.band().layer()).isEqualTo(MarginLayer.PRODUCT_TYPE);
        assertThat(tier.band().floorUnitPrice()).isEqualByComparingTo("1035");
        assertThat(tier.band().suggestedUnitPrice()).isEqualByComparingTo("1300");
        assertThat(bands.read("LY-1", 9).cost().missing()).isEqualTo(CostSheet.MissingCost.BELOW_LOWEST_BREAK);
        assertThat(bands.read("LY-2", 9).cost().missing()).isEqualTo(CostSheet.MissingCost.NO_COST);
        assertThat(new CostBands(policy, Map.of("LY-1", sheet), Map.of(), TODAY.plusDays(6)).read("LY-1", 60)
                .cost().missing()).isEqualTo(CostSheet.MissingCost.COST_EXPIRED);
        assertThat(bands.read("LY-1", 60, policy.withProductType(TYPE, null)).band().layer())
                .isEqualTo(MarginLayer.DEFAULT);
    }

    @Test
    @DisplayName("The settings' bounds, and a save moves exactly the fields that changed")
    void settings() {
        refused(() -> company("10", "30", 20), ErrorCode.MARGIN_POLICY_INVALID, "suggestedPriceStep");
        refused(() -> new PricingPolicy(MarginPair.of("1", "2"), 1, 0, 7, LocalTime.NOON, 16, 8),
                ErrorCode.MARGIN_POLICY_INVALID, "costValidityDays");
        refused(() -> new PricingPolicy(MarginPair.of("1", "2"), 1, 30, 61, LocalTime.NOON, 16, 8),
                ErrorCode.MARGIN_POLICY_INVALID, "costExpiryNoticeDays");
        refused(() -> new PricingPolicy(MarginPair.of("1", "2"), 1, 30, 7, null, 16, 8),
                ErrorCode.MARGIN_POLICY_INVALID, "costDigestTime");
        refused(() -> new PricingPolicy(MarginPair.of("1", "2"), 1, 30, 7, LocalTime.NOON, 241, 8),
                ErrorCode.MARGIN_POLICY_INVALID, "costRequestDueHours");

        PricingPolicy before = company("10", "30", 1);
        assertThat(before.changesTo(company("10.00", "30.0", 1))).isEmpty();
        PricingPolicy after = new PricingPolicy(MarginPair.of("12", "30"), 100, 30, 7, LocalTime.of(9, 30), 16, 8);
        assertThat(before.changesTo(after)).extracting(PricingPolicy.Change::field).containsExactly(
                PricingPolicy.Field.MARKUP, PricingPolicy.Field.SUGGESTED_PRICE_STEP,
                PricingPolicy.Field.COST_DIGEST_TIME);
        PricingPolicy.Change digest = before.changesTo(after).get(2);
        assertThat(digest.valueBefore()).isEqualTo(480);
        assertThat(digest.valueAfter()).isEqualTo(570);
        assertThat(before.changesTo(after).get(0).pairAfter().minPercent()).isEqualByComparingTo(BigDecimal.valueOf(12));
    }
}
