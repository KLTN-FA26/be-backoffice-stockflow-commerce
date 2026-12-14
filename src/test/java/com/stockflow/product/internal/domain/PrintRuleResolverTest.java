package com.stockflow.product.internal.domain;

import com.stockflow.product.api.PrintOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.flat;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.framed;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.mm;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.screen;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.seamed;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.spec;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The effective rule, steps 1-9 of plan §3.2: the type (manual before automatic), the cell, the exception over the
 * cell over the method, a one-colour exception, and an impossible merge reported rather than offered.
 */
class PrintRuleResolverTest {

    private static final Map<String, Object> PAPER_CUP = Map.of("kind", "parametric-cup", "material", "paper-white");

    private PrintProductType paperCup;
    private PrintProductType kraftCup;
    private PrintProductType bag;
    private PrintMethod screenMethod;
    private PrintMethod offset;
    private final UUID template = UUID.randomUUID();
    private final UUID variant = UUID.randomUUID();

    @BeforeEach
    void seedLikeConfiguration() {
        paperCup = PrintProductType.create(UUID.randomUUID(), "CUP_PAPER_WHITE", PrintShape.CUP, "Ly giấy trắng", 10,
                List.of("paper-white"));
        kraftCup = PrintProductType.create(UUID.randomUUID(), "CUP_KRAFT", PrintShape.CUP, "Ly kraft", 20,
                List.of("kraft"));
        bag = PrintProductType.create(UUID.randomUUID(), "BAG_KRAFT_BROWN", PrintShape.BAG, "Túi kraft", 50,
                List.of("kraft-brown"));
        screenMethod = PrintMethod.create(UUID.randomUUID(), "SCREEN", screen());
        screenMethod.putCell(UUID.randomUUID(), paperCup.id(), PrintShape.CUP, PrintLayout.ONE_SIDE, framed("60"), 0L);
        screenMethod.putCell(UUID.randomUUID(), kraftCup.id(), PrintShape.CUP, PrintLayout.TWO_SIDES, framed("60"),
                0L);
        screenMethod.putCell(UUID.randomUUID(), bag.id(), PrintShape.BAG, PrintLayout.ONE_SIDE, flat(), 0L);
        PrintMethodSpec offsetSpec = new PrintMethodSpec("In offset", PrintInkMode.PROCESS_SPOT, 6, false, false,
                false, PrintToneMode.PHOTO, mm("0.10"), mm("6"), mm("0.15"), mm("7"), true, OverLimitPolicy.BLOCK,
                TaperedCupArtwork.FLAT_DEVELOPED, null, 30);
        offset = PrintMethod.create(UUID.randomUUID(), "OFFSET", offsetSpec);
        offset.putCell(UUID.randomUUID(), paperCup.id(), PrintShape.CUP, PrintLayout.FULL_WRAP,
                seamed(SeamMode.GLUE, "13"), 0L);
    }

    private PrintRuleResolver resolver() {
        return new PrintRuleResolver(List.of(offset, screenMethod), List.of(paperCup, kraftCup, bag));
    }

    private TemplatePrintFacts facts(Map<String, Object> model) {
        return TemplatePrintFacts.of(template, variant, model);
    }

    @Test
    @DisplayName("Automatic match by shape and material: one option per cell, methods by sort order, values sourced")
    void automaticMatch() {
        PrintRuleResolver.Resolution r = resolver().resolve(facts(PAPER_CUP), null, List.of());

        assertThat(r.type()).isEqualTo(paperCup);
        assertThat(r.typeSource()).isEqualTo(PrintRuleResolver.TypeSource.AUTOMATIC);
        assertThat(r.typeProblem()).isNull();
        assertThat(r.options()).extracting(PrintOption::methodCode, PrintOption::printLayout)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("SCREEN", "ONE_SIDE"),
                        org.assertj.core.groups.Tuple.tuple("OFFSET", "FULL_WRAP"));
        PrintOption screenOption = r.options().get(0);
        assertThat(screenOption.maxColours()).isEqualTo(3);
        assertThat(screenOption.frameWidthMm()).isEqualByComparingTo("60");
        assertThat(screenOption.seamMode()).isNull();
        assertThat(screenOption.sources()).containsEntry("allowed", "MATRIX").containsEntry("maxColours", "METHOD")
                .containsEntry("frameWidthMm", "MATRIX").containsEntry("whiteInk", "METHOD")
                .doesNotContainKey("frameHeightMm");
        assertThat(screenOption.fingerprint()).isEqualTo(PrintRuleFingerprint.of(screenOption));
        PrintOption offsetOption = r.options().get(1);
        assertThat(offsetOption.seamMode()).isEqualTo("GLUE");
        assertThat(offsetOption.seamGapMm()).isEqualByComparingTo("13");
        assertThat(r.incomplete()).isEmpty();
    }

    @Test
    @DisplayName("An exception switches a cell off, switches one on, or overrides a value - and says so")
    void exceptionsOverTheMatrix() {
        PrintVariantRule off = PrintVariantRule.switchOff(UUID.randomUUID(), variant, offset.id(),
                PrintLayout.FULL_WRAP, "Khách không in quanh thân");
        PrintVariantRule twoSides = PrintVariantRule.allow(UUID.randomUUID(), variant, screenMethod.id(),
                PrintLayout.TWO_SIDES, framed("55"), "Khuôn riêng hai mặt");
        PrintVariantRule fewerColours = PrintVariantRule.allow(UUID.randomUUID(), variant, screenMethod.id(),
                PrintLayout.ONE_SIDE, new PrintCellValues(2, null, null, null, null, null, null, null, mm("0")),
                "Máy hai màu");
        PrintVariantRule otherVariant = PrintVariantRule.switchOff(UUID.randomUUID(), UUID.randomUUID(),
                screenMethod.id(), PrintLayout.ONE_SIDE, "Not this variant's");

        PrintRuleResolver.Resolution r = resolver().resolve(facts(PAPER_CUP), null,
                List.of(off, twoSides, fewerColours, otherVariant));

        assertThat(r.options()).extracting(PrintOption::methodCode, PrintOption::printLayout)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("SCREEN", "ONE_SIDE"),
                        org.assertj.core.groups.Tuple.tuple("SCREEN", "TWO_SIDES"));
        PrintOption oneSide = r.options().get(0);
        assertThat(oneSide.maxColours()).isEqualTo(2);
        assertThat(oneSide.bleedMm()).isEqualByComparingTo("0");
        assertThat(oneSide.frameWidthMm()).as("the cell's, not overridden").isEqualByComparingTo("60");
        assertThat(oneSide.sources()).containsEntry("allowed", "EXCEPTION").containsEntry("maxColours", "EXCEPTION")
                .containsEntry("bleedMm", "EXCEPTION").containsEntry("frameWidthMm", "MATRIX");
        PrintOption twoSidesOption = r.options().get(1);
        assertThat(twoSidesOption.frameWidthMm()).isEqualByComparingTo("55");
        assertThat(twoSidesOption.sources()).containsEntry("frameWidthMm", "EXCEPTION");
    }

    @Test
    @DisplayName("A manual type wins over the automatic match; an inactive one gives nothing and says why")
    void manualType() {
        PrintRuleResolver.Resolution moved = resolver().resolve(facts(PAPER_CUP), kraftCup.id(),
                List.of());
        assertThat(moved.type()).isEqualTo(kraftCup);
        assertThat(moved.typeSource()).isEqualTo(PrintRuleResolver.TypeSource.MANUAL);
        assertThat(moved.options()).extracting(PrintOption::methodCode, PrintOption::printLayout)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("SCREEN", "TWO_SIDES"));
        assertThat(moved.options().get(0).productTypeCode()).isEqualTo("CUP_KRAFT");

        kraftCup.deactivate(kraftCup.version());
        PrintRuleResolver.Resolution inactive = resolver().resolve(facts(PAPER_CUP), kraftCup.id(),
                List.of());
        assertThat(inactive.type()).isNull();
        assertThat(inactive.typeProblem()).isEqualTo(PrintRuleResolver.TypeProblem.MANUAL_TYPE_INACTIVE);
        assertThat(inactive.manualType()).isEqualTo(kraftCup);
        assertThat(inactive.options()).isEmpty();

        PrintRuleResolver.Resolution otherShape = resolver().resolve(facts(PAPER_CUP), bag.id(),
                List.of());
        assertThat(otherShape.typeProblem()).isEqualTo(PrintRuleResolver.TypeProblem.MANUAL_TYPE_OTHER_SHAPE);
        assertThat(otherShape.options()).isEmpty();
    }

    @Test
    @DisplayName("No model, or no ACTIVE type for the material: no type, nothing from the matrix")
    void noType() {
        PrintRuleResolver.Resolution noModel = resolver().resolve(facts(null), null, List.of());
        assertThat(noModel.typeProblem()).isEqualTo(PrintRuleResolver.TypeProblem.NO_MODEL);
        assertThat(noModel.options()).isEmpty();

        PrintRuleResolver.Resolution pet = resolver().resolve(
                facts(Map.of("kind", "parametric-cup", "material", "pet-clear")), null, List.of());
        assertThat(pet.typeProblem()).isEqualTo(PrintRuleResolver.TypeProblem.NO_ACTIVE_TYPE);
        assertThat(pet.options()).isEmpty();
    }

    @Test
    @DisplayName("One colour is a variant exception (what BLACK_ONLY became): white stays the method's, sourced METHOD")
    void oneColourException() {
        PrintOption full = resolver().resolve(facts(PAPER_CUP), null, List.of()).options().get(0);
        PrintVariantRule oneColour = PrintVariantRule.allow(UUID.randomUUID(), variant, full.printMethodId(),
                PrintLayout.valueOf(full.printLayout()),
                new PrintCellValues(1, null, null, null, null, null, null, null, null), "Tối đa 1 màu");
        PrintOption one = resolver().resolve(facts(PAPER_CUP), null, List.of(oneColour)).options().stream()
                .filter(o -> o.printMethodId().equals(full.printMethodId())
                        && o.printLayout().equals(full.printLayout()))
                .findFirst().orElseThrow();

        assertThat(one.maxColours()).isEqualTo(1);
        assertThat(one.whiteInk()).isEqualTo(full.whiteInk());
        assertThat(one.whiteUnderbase()).isEqualTo(full.whiteUnderbase());
        assertThat(one.sources()).containsEntry("maxColours", "EXCEPTION").containsEntry("whiteInk", "METHOD")
                .doesNotContainValue("TEMPLATE");
        assertThat(one.fingerprint()).isNotEqualTo(full.fingerprint());
    }

    @Test
    @DisplayName("An inactive method gives no option")
    void inactiveMethod() {
        offset.deactivate(offset.version());
        assertThat(resolver().resolve(facts(PAPER_CUP), null, List.of()).options())
                .extracting(PrintOption::methodCode).containsOnly("SCREEN");
    }

    @Test
    @DisplayName("A cell switched on without the geometry its layout needs is INCOMPLETE, not offered")
    void incomplete() {
        PrintVariantRule noFrame = PrintVariantRule.allow(UUID.randomUUID(), variant, offset.id(),
                PrintLayout.ONE_SIDE, PrintCellValues.NONE, "Thử một mặt");
        PrintRuleResolver.Resolution r = resolver().resolve(facts(PAPER_CUP), null, List.of(noFrame));

        assertThat(r.options()).extracting(PrintOption::methodCode, PrintOption::printLayout)
                .doesNotContain(org.assertj.core.groups.Tuple.tuple("OFFSET", "ONE_SIDE"));
        assertThat(r.incomplete()).singleElement().satisfies(i -> {
            assertThat(i.methodCode()).isEqualTo("OFFSET");
            assertThat(i.layout()).isEqualTo(PrintLayout.ONE_SIDE);
            assertThat(i.field()).isEqualTo("frameWidthMm");
            assertThat(i.reason()).isNotBlank();
        });
    }

    @Test
    @DisplayName("A cell only an exception switches on, with no margin or bleed: 0.00 in the option")
    void absentMarginsAreZero() {
        PrintMethod pad = PrintMethod.create(UUID.randomUUID(), "PAD", spec(PrintInkMode.SPOT, 2, false, false,
                false));
        PrintVariantRule on = PrintVariantRule.allow(UUID.randomUUID(), variant, pad.id(), PrintLayout.ONE_SIDE,
                PrintCellValues.NONE, "Máy tampon riêng");
        PrintOption option = new PrintRuleResolver(List.of(pad), List.of(bag)).resolve(
                        facts(Map.of("kind", "parametric-bag", "material", "kraft-brown")), null,
                        List.of(on))
                .options().get(0);
        assertThat(option.sources()).doesNotContainKey("safeTopMm");
        assertThat(option.safeTopMm()).isEqualTo(new BigDecimal("0.00"));
        assertThat(option.bleedMm()).isEqualTo(new BigDecimal("0.00"));
    }

    private static Map<String, Object> cup(String material, double top, double bottom, double height) {
        return Map.of("kind", "parametric-cup", "material", material, "topDiameterMm", top,
                "bottomDiameterMm", bottom, "heightMm", height, "bandTopOffsetMm", 5, "bandBottomOffsetMm", 5);
    }

    @Test
    @DisplayName("A frame wider than this template's band is BAND, not offered; a seam all round is not measured")
    void aFrameWiderThanTheBandIsNotOffered() {
        // About 53 mm round at the middle of the band: the 60 mm frame of the paper cup's one-side cell does not fit.
        PrintRuleResolver.Resolution small = resolver().resolve(facts(cup("paper-white", 18, 16, 40)),
                null, List.of());
        assertThat(small.options()).extracting(PrintOption::methodCode).containsExactly("OFFSET");
        assertThat(small.incomplete()).singleElement().satisfies(i -> {
            assertThat(i.methodCode()).isEqualTo("SCREEN");
            assertThat(i.problem()).isEqualTo(PrintRuleResolver.Problem.BAND);
            assertThat(i.field()).isEqualTo("frameWidthMm");
            assertThat(i.reason()).contains("60");
        });

        // A cup of the demo's size takes it.
        PrintRuleResolver.Resolution large = resolver().resolve(facts(cup("paper-white", 90, 60, 110)),
                null, List.of());
        assertThat(large.incomplete()).isEmpty();
        assertThat(large.options()).extracting(PrintOption::methodCode).containsExactly("SCREEN", "OFFSET");
    }

    @Test
    @DisplayName("On two sides each frame has half the band: a cup that fits 60 mm once does not fit it twice")
    void twoSidesHaveHalfTheBandEach() {
        PrintRuleResolver.Resolution kraft = resolver().resolve(facts(cup("kraft", 36, 30, 60)), null,
                List.of());
        assertThat(kraft.options()).isEmpty();
        assertThat(kraft.incomplete()).singleElement().satisfies(i -> {
            assertThat(i.layout()).isEqualTo(PrintLayout.TWO_SIDES);
            assertThat(i.problem()).isEqualTo(PrintRuleResolver.Problem.BAND);
        });
    }

    @Test
    @DisplayName("A frame taller than the band is BAND on frameHeightMm")
    void aFrameTallerThanTheBand() {
        PrintVariantRule tall = PrintVariantRule.allow(UUID.randomUUID(), variant, screenMethod.id(),
                PrintLayout.ONE_SIDE, new PrintCellValues(null, null, mm("80"), null, null, null, null, null, null),
                "Khung cao");
        PrintRuleResolver.Resolution r = resolver().resolve(facts(cup("paper-white", 90, 60, 60)),
                null, List.of(tall));
        assertThat(r.incomplete()).singleElement().satisfies(i -> {
            assertThat(i.field()).isEqualTo("frameHeightMm");
            assertThat(i.problem()).isEqualTo(PrintRuleResolver.Problem.BAND);
        });
    }

    @Test
    @DisplayName("The band: middle circumference and height along the wall; none without the measures, none for a bag")
    void bandOfTheModel() {
        TemplatePrintFacts.Band cylinder = TemplatePrintFacts.band(cup("paper-white", 80, 80, 100));
        assertThat(cylinder.circumferenceMm()).isCloseTo(Math.PI * 80, org.assertj.core.data.Offset.offset(0.001));
        assertThat(cylinder.heightMm()).isCloseTo(90, org.assertj.core.data.Offset.offset(0.001));
        // A cone from 90 to 60 mm over its slant, offsets equal: the middle of the band is the middle of the wall.
        TemplatePrintFacts.Band cone = TemplatePrintFacts.band(cup("paper-white", 90, 60, 110));
        assertThat(cone.circumferenceMm()).isCloseTo(Math.PI * 75, org.assertj.core.data.Offset.offset(0.001));
        assertThat(TemplatePrintFacts.band(PAPER_CUP)).isNull();
        assertThat(facts(Map.of("kind", "parametric-bag", "material", "kraft-brown")).band()).isNull();
    }
}
