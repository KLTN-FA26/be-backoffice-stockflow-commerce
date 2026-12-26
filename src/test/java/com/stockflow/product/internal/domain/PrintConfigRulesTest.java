package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * The print areas a template's model computes, against the numbers the storefront's mock templates were computed with
 * (its {@code design-templates.ts}: the 12 oz cup's sector 230.04 / 327.05 / 0.84894 and box 269.39 x 117.43, the band
 * closing once round the cup with no glue flap since 2026-12-01), and the models a Sales Manager may not save.
 *
 * <p>The literals are the point: the same formula runs in the storefront and the back office, each pinned by its own
 * test with these numbers (FE request 2026-11-15 BE-6), so whichever side changes it fails here or there. Never replace
 * them with values computed by {@link CupGeometry}.</p>
 */
class PrintConfigRulesTest {

    private static final CupModel CUP_12OZ = new CupModel(90, 60, 110, 3, 6, 8, "paper-white");
    private static final CupModel CUP_8OZ = new CupModel(80, 56, 92, 3, 6, 8, "kraft");
    private static final BagModel BAG_M = new BagModel(260, 120, 320, 40, 0, "kraft-brown");
    private static final List<PrintConfigRules.AreaSpec> WALL =
            List.of(new PrintConfigRules.AreaSpec("BODY", "Thân ly"));
    private static final List<PrintConfigRules.AreaSpec> SIDES = List.of(
            new PrintConfigRules.AreaSpec("FRONT", "Mặt trước"),
            new PrintConfigRules.AreaSpec("BACK", "Mặt sau"),
            new PrintConfigRules.AreaSpec("LEFT", "Hông trái"),
            new PrintConfigRules.AreaSpec("RIGHT", "Hông phải"));
    private static final BoxModel BOX_M = new BoxModel(200, 150, 80, "kraft-white");
    private static final List<PrintConfigRules.AreaSpec> FACES = List.of(
            new PrintConfigRules.AreaSpec("TOP", "Mặt nắp"),
            new PrintConfigRules.AreaSpec("FRONT", "Mặt trước"),
            new PrintConfigRules.AreaSpec("BACK", "Mặt sau"),
            new PrintConfigRules.AreaSpec("LEFT", "Mặt trái"),
            new PrintConfigRules.AreaSpec("RIGHT", "Mặt phải"),
            new PrintConfigRules.AreaSpec("BOTTOM", "Mặt đáy"));

    @Test
    void aConicalCupUnrollsToTheSectorTheStorefrontComputes() {
        PrintArea wall = PrintConfigRules.areas(CUP_12OZ, WALL).get(0);

        assertThat(wall.code()).isEqualTo("BODY");
        assertThat(wall.meshPart()).isEqualTo("body");
        var sector = (PrintAreaShape.AnnularSector) wall.shape();
        assertThat(sector.innerRadiusMm()).isCloseTo(230.04, within(0.005));
        assertThat(sector.outerRadiusMm()).isCloseTo(327.05, within(0.005));
        assertThat(sector.sweepRad()).isCloseTo(0.84894, within(0.000005));
        assertThat(wall.widthMm()).isCloseTo(269.39, within(0.005));
        assertThat(wall.heightMm()).isCloseTo(117.43, within(0.005));

        var small = (PrintAreaShape.AnnularSector) PrintConfigRules.areas(CUP_8OZ, WALL).get(0).shape();
        assertThat(small.innerRadiusMm()).isCloseTo(224.49, within(0.005));
        assertThat(small.outerRadiusMm()).isCloseTo(303.26, within(0.005));
        assertThat(small.sweepRad()).isCloseTo(0.81266, within(0.000005));
    }

    @Test
    void aStraightWalledCupUnrollsToARectangleOfItsCircumferenceAndBand() {
        var cylinder = new CupModel(80, 79.5, 100, 3, 5, 5, "pet-clear");

        PrintArea wall = PrintConfigRules.areas(cylinder, WALL).get(0);

        assertThat(wall.shape()).isInstanceOf(PrintAreaShape.Rect.class);
        assertThat(wall.widthMm()).isCloseTo(Math.PI * 80, within(0.005));
        assertThat(wall.heightMm()).isCloseTo(Math.hypot(100, 0.25) - 10, within(0.005));
    }

    @Test
    void aBagHasFourSidesAsTallAsTheBagLessItsTopFold() {
        List<PrintArea> sides = PrintConfigRules.areas(BAG_M, SIDES);

        assertThat(sides).extracting(PrintArea::code).containsExactly("FRONT", "BACK", "LEFT", "RIGHT");
        assertThat(sides).extracting(PrintArea::widthMm).containsExactly(260d, 260d, 120d, 120d);
        assertThat(sides).extracting(PrintArea::heightMm).containsOnly(280d);
        assertThat(sides).extracting(PrintArea::meshPart).containsExactly("front", "back", "left", "right");
        assertThat(sides).allSatisfy(side -> assertThat(side.shape()).isInstanceOf(PrintAreaShape.Rect.class));
    }

    @Test
    void aBagsBottomMarginIsTakenOffItsSidesToo() {
        // kltn-docs 01 §4.10 (2026-12-03): the band along the base is unprinted, measured on the file like the top fold
        List<PrintArea> sides = PrintConfigRules.areas(new BagModel(260, 120, 320, 40, 15, "kraft-brown"), SIDES);

        assertThat(sides).extracting(PrintArea::heightMm).containsOnly(265d);
    }

    /** Owner decision 2026-12-26: the lid first, the base last, every face whole, whatever order they are sent in. */
    @Test
    void aBoxHasSixFacesPrintedToTheirEdges() {
        List<PrintArea> faces = PrintConfigRules.areas(BOX_M, FACES);

        assertThat(faces).extracting(PrintArea::code)
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        assertThat(faces).extracting(PrintArea::name)
                .containsExactly("Mặt nắp", "Mặt trước", "Mặt sau", "Mặt trái", "Mặt phải", "Mặt đáy");
        assertThat(faces).extracting(PrintArea::widthMm).containsExactly(200d, 200d, 200d, 150d, 150d, 200d);
        assertThat(faces).extracting(PrintArea::heightMm).containsExactly(150d, 80d, 80d, 80d, 80d, 150d);
        assertThat(faces).extracting(PrintArea::meshPart)
                .containsExactly("top", "front", "back", "left", "right", "bottom");
        assertThat(faces).allSatisfy(face -> assertThat(face.shape()).isInstanceOf(PrintAreaShape.Rect.class));

        assertThat(PrintConfigRules.areas(BOX_M, FACES.reversed())).isEqualTo(faces);
    }

    @Test
    void anAreaTheModelDoesNotHaveOrAMissingOneIsRefused() {
        refused(() -> PrintConfigRules.areas(BOX_M, SIDES), "six print areas");
        refused(() -> PrintConfigRules.areas(BOX_M, FACES.subList(0, 5)), "six print areas");
        refused(() -> PrintConfigRules.areas(BAG_M, FACES), "four print areas");
        refused(() -> PrintConfigRules.areas(CUP_12OZ, SIDES), "one print area, BODY");
        refused(() -> PrintConfigRules.areas(BAG_M, SIDES.subList(0, 3)), "four print areas");
        refused(() -> PrintConfigRules.areas(BAG_M, List.of(SIDES.get(0), SIDES.get(0), SIDES.get(1), SIDES.get(2))),
                "listed once");
    }

    @Test
    void impossibleSizesAreRefused() {
        refused(() -> PrintConfigRules.areas(new CupModel(60, 90, 110, 3, 6, 8, "kraft"), WALL),
                "base cannot be wider");
        refused(() -> PrintConfigRules.areas(new CupModel(90, 60, 10, 3, 10, 10, "kraft"), WALL), "no band");
        // Which material codes exist is data (print materials, 2026-12-20): only the form is the rules' own.
        refused(() -> PrintConfigRules.areas(new CupModel(90, 60, 110, 3, 6, 8, "Glass Cup"), WALL), "material");
        refused(() -> PrintConfigRules.areas(new CupModel(0, 60, 110, 3, 6, 8, "kraft"), WALL), "top diameter");
        refused(() -> PrintConfigRules.areas(new CupModel(Double.NaN, 60, 110, 3, 6, 8, "kraft"), WALL),
                "top diameter");
        refused(() -> PrintConfigRules.areas(new BagModel(260, 120, 40, 40, 0, "kraft-brown"), SIDES),
                "top fold");
        refused(() -> PrintConfigRules.areas(new BagModel(260, 120, 320, 40, -1, "kraft-brown"), SIDES),
                "bottom margin");
        refused(() -> PrintConfigRules.areas(new BagModel(260, 120, 100, 40, 60, "kraft-brown"), SIDES),
                "no height to print");
        refused(() -> PrintConfigRules.areas(new BoxModel(0, 150, 80, "kraft-white"), FACES), "width");
        refused(() -> PrintConfigRules.areas(new BoxModel(200, Double.NaN, 80, "kraft-white"), FACES), "depth");
        refused(() -> PrintConfigRules.areas(new BoxModel(200, 150, 2000.01, "kraft-white"), FACES), "height");
        assertThat(PrintConfigRules.areas(new BoxModel(2000, 2000, 2000, "kraft-white"), FACES)).hasSize(6);
    }

    @Test
    void aConeTooSteepIsRefusedBeforeAnyGeometryIsComputed() {
        refused(() -> PrintConfigRules.areas(new CupModel(80, 1e-6, 110, 3, 6, 0, "kraft"), WALL), "at least 10 mm");
        // Rim 200 mm, base 10 mm, 10 mm tall: the band unrolls to almost a full turn - with no glue flap it still
        // closes once round the cup, so it has an area (2026-12-01).
        assertThat(PrintConfigRules.areas(new CupModel(200, 10, 10, 0, 0, 0, "kraft"), WALL)).hasSize(1);
    }

    @Test
    void limitsAreCheckedAndFormatsDeduplicated() {
        var limits = PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png", "image/jpeg", "image/png"), 20, List.of("roboto-slab", "roboto-slab")));

        assertThat(limits.allowedFileFormats()).containsExactly("image/png", "image/jpeg");
        assertThat(limits.allowedFontCodes()).containsExactly("roboto-slab");

        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("PNG"), 20, null)), "image/png");
        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/svg+xml"), 20, null)), "image/png");
        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png"), 51, null)), "largest upload");
        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(10,
                List.of("image/png"), 20, null)), "resolution");
        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png"), 20, List.of())), "font");
        refused(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                java.util.Arrays.asList("image/png", null), 20, null)), "empty");
    }

    /**
     * FE request 2026-11-18 BE-12: every refusal names the request field it is about, by the path of
     * {@code CustomizationTemplateRequest} - a print area by its index in the request, not by its code.
     */
    @Test
    void everyRefusalNamesTheFieldAtFault() {
        refusedAt(() -> PrintConfigRules.areas(new CupModel(90, 60, 110, -1, 6, 8, "kraft"), WALL), "model.rimMm");
        refusedAt(() -> PrintConfigRules.areas(new CupModel(60, 90, 110, 3, 6, 8, "kraft"), WALL),
                "model.bottomDiameterMm");
        refusedAt(() -> PrintConfigRules.areas(new CupModel(90, 60, 110, 3, 6, 8, "Glass Cup"), WALL),
                "model.material");
        refusedAt(() -> PrintConfigRules.areas(new CupModel(90, 60, 10, 3, 10, 10, "kraft"), WALL),
                "model.bandTopOffsetMm", "model.bandBottomOffsetMm");
        refusedAt(() -> PrintConfigRules.areas(new BagModel(260, 120, 40, 40, 0, "kraft-brown"), SIDES),
                "model.topFoldMm", "model.bottomMarginMm");
        refusedAt(() -> PrintConfigRules.areas(new BagModel(260, 120, 320, 40, -1, "kraft-brown"), SIDES),
                "model.bottomMarginMm");
        refusedAt(() -> PrintConfigRules.areas(new BoxModel(-1, 150, 80, "kraft-white"), FACES), "model.widthMm");
        refusedAt(() -> PrintConfigRules.areas(new BoxModel(200, 0, 80, "kraft-white"), FACES), "model.depthMm");
        refusedAt(() -> PrintConfigRules.areas(new BoxModel(200, 150, 0, "kraft-white"), FACES), "model.heightMm");
        refusedAt(() -> PrintConfigRules.areas(new BoxModel(200, 150, 80, null), FACES), "model.material");
        refusedAt(() -> PrintConfigRules.areas(BOX_M, FACES.subList(0, 5)), "printAreas");
        refusedAt(() -> PrintConfigRules.areas(BAG_M, SIDES.subList(0, 3)), "printAreas");
        // RIGHT is the fourth entry of the request: its index, not the model's order, names it.
        refusedAt(() -> PrintConfigRules.areas(BAG_M, List.of(SIDES.get(0), SIDES.get(1), SIDES.get(2),
                new PrintConfigRules.AreaSpec("RIGHT", " "))), "printAreas[3].name");
        refusedAt(() -> PrintConfigRules.areas(BAG_M, List.of(SIDES.get(0), SIDES.get(0))), "printAreas[1].code");
        refusedAt(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png", "image/svg+xml"), 20, null)), "allowedFileFormats[1]");
        refusedAt(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(10,
                List.of("image/png"), 20, null)), "minDpi");

        assertThatThrownBy(() -> PrintConfigRules.areas(BAG_M, SIDES.subList(0, 3)))
                .extracting(ex -> ((BusinessException) ex).fieldErrors().get(0))
                .satisfies(error -> {
                    assertThat(error.code()).isEqualTo("PrintAreaSet");
                    assertThat(error.message()).isEqualTo("A bag has four print areas: FRONT, BACK, LEFT and RIGHT");
                });
        assertThatThrownBy(() -> PrintConfigRules.areas(BOX_M, SIDES))
                .extracting(ex -> ((BusinessException) ex).fieldErrors().get(0).code()).isEqualTo("PrintAreaSet");
    }

    /** kltn-docs 01 §4.10: a cup may be PP. */
    @Test
    void aCupMayBePp() {
        assertThat(PrintConfigRules.areas(new CupModel(90, 60, 110, 3, 6, 8, "pp"), WALL)).hasSize(1);
    }

    /** FE request BE-18: only the studio's own fonts; none named is every font. */
    @Test
    void aTemplateNamesOnlyTheStudiosFonts() {
        assertThat(PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png"), 20, List.of("be-vietnam-pro", "pacifico"))).allowedFontCodes())
                .containsExactly("be-vietnam-pro", "pacifico");
        assertThat(PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png"), 20, null)).allowedFontCodes()).isNull();
        assertThatThrownBy(() -> PrintConfigRules.requireValid(new PrintConfigRules.Limits(300,
                List.of("image/png"), 20, List.of("montserrat", "Montserrat"))))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException refusal = (BusinessException) ex;
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(refusal.fieldErrors()).singleElement().satisfies(error -> {
                        assertThat(error.field()).isEqualTo("allowedFontCodes");
                        assertThat(error.messageKey()).isEqualTo("refusal.printConfig.fontUnknown");
                        assertThat(error.messageArguments()).containsExactly("Montserrat");
                    });
                });
        assertThat(com.stockflow.product.api.PrintFont.values()).extracting(
                com.stockflow.product.api.PrintFont::code).containsExactly("be-vietnam-pro", "montserrat",
                "roboto-slab", "playfair-display", "oswald", "dancing-script", "lobster", "pacifico", "amatic-sc",
                "yeseva-one", "mali", "great-vibes", "alfa-slab-one", "bungee");
    }

    private static void refusedAt(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String... fields) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException refusal = (BusinessException) ex;
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.PRINT_CONFIG_INVALID);
                    assertThat(refusal.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                            .containsExactly(fields);
                    assertThat(refusal.fieldErrors()).allSatisfy(error -> {
                        assertThat(error.message()).isEqualTo(refusal.getMessage());
                        assertThat(error.code()).isNotBlank();
                    });
                });
    }

    private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String reason) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(reason)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.PRINT_CONFIG_INVALID);
    }
}
