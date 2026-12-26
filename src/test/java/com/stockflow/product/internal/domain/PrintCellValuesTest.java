package com.stockflow.product.internal.domain;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.flat;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.framed;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.mm;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.refusedAt;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.seamed;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The geometry of a matrix cell ([J] of c4: ck_print_method_rules_frame, _seam, _safe) and the band fit no CHECK can
 * see; the merge and completeness the effective rule applies to an exception (c5).
 */
class PrintCellValuesTest {

    private static PrintMethodRule cell(PrintShape shape, PrintLayout layout, PrintCellValues values) {
        return new PrintMethodRule(UUID.randomUUID(), UUID.randomUUID(), shape, layout, values, 0);
    }

    @Test
    void aCupOnOneOrTwoSidesNeedsAFrameAndABagHasNone() {
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.ONE_SIDE, framed(null)), "frameWidthMm");
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.TWO_SIDES, framed(null)), "frameWidthMm");
        refusedAt(() -> cell(PrintShape.BAG, PrintLayout.ONE_SIDE, framed("60")), "frameWidthMm");
        refusedAt(() -> cell(PrintShape.BAG, PrintLayout.ONE_SIDE,
                new PrintCellValues(null, null, mm("50"), null, null, mm("0"), mm("0"), mm("0"), mm("0"))),
                "frameHeightMm");
        assertThat(cell(PrintShape.BAG, PrintLayout.FULL_WRAP, flat()).values().isCompleteFor(PrintShape.BAG,
                PrintLayout.FULL_WRAP)).isTrue();
    }

    @Test
    void aBoxHasNoFrameAndNoSeamInAnyLayout() {
        for (PrintLayout layout : PrintLayout.values()) {
            assertThat(cell(PrintShape.BOX, layout, flat()).values().isCompleteFor(PrintShape.BOX, layout)).isTrue();
            refusedAt(() -> cell(PrintShape.BOX, layout, framed("60")), "frameWidthMm");
            refusedAt(() -> cell(PrintShape.BOX, layout, seamed(SeamMode.GLUE, "13")), "seamMode");
        }
    }

    @Test
    void aCupAllRoundNeedsASeamAndNothingElseHasOne() {
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.FULL_WRAP, seamed(null, null)), "seamMode");
        refusedAt(() -> cell(PrintShape.BAG, PrintLayout.FULL_WRAP, seamed(SeamMode.GAP, "5")), "seamMode");
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.ONE_SIDE,
                new PrintCellValues(null, mm("60"), null, SeamMode.GLUE, mm("13"), mm("3"), mm("3"), mm("3"),
                        mm("0"))), "seamMode");
        assertThat(cell(PrintShape.CUP, PrintLayout.FULL_WRAP, seamed(SeamMode.GLUE, "13")).values().seamGapMm())
                .isEqualByComparingTo("13");
    }

    @Test
    void aSeamHasItsWidthAndAGapIsMoreThanZero() {
        refusedAt(() -> seamed(SeamMode.GLUE, null), "seamMode", "seamGapMm");
        refusedAt(() -> seamed(SeamMode.GAP, "0"), "seamGapMm");
        assertThat(seamed(SeamMode.OVERLAP, "0").seamGapMm()).isEqualByComparingTo("0");
        // On a cell a width never stands without its seam; an exception may override the width alone.
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.FULL_WRAP,
                new PrintCellValues(null, null, null, null, mm("5"), mm("3"), mm("3"), mm("3"), mm("0"))),
                "seamMode", "seamGapMm");
        assertThat(new PrintCellValues(null, null, null, null, mm("5"), null, null, null, null).seamGapMm())
                .isEqualByComparingTo("5");
    }

    @Test
    void marginsAndBleedAreZeroOrMoreAndACellStatesThem() {
        refusedAt(() -> new PrintCellValues(null, mm("60"), null, null, null, mm("-1"), mm("3"), mm("3"), mm("0")),
                "safeTopMm");
        refusedAt(() -> new PrintCellValues(null, mm("60"), null, null, null, mm("3"), mm("3"), mm("3"),
                mm("-0.5")), "bleedMm");
        refusedAt(() -> cell(PrintShape.CUP, PrintLayout.ONE_SIDE,
                new PrintCellValues(null, mm("60"), null, null, null, mm("3"), mm("3"), mm("3"), null)), "bleedMm");
        refusedAt(() -> new PrintCellValues(13, null, null, null, null, null, null, null, null), "maxColours");
    }

    @Test
    void sizesKeepTwoDecimalsAndAreNeverRoundedSilently() {
        assertThat(framed("60").frameWidthMm()).isEqualTo(mm("60.00"));
        assertThat(new PrintCellValues(null, mm("60.000"), null, null, null, null, null, null, null).frameWidthMm())
                .isEqualTo(mm("60.00"));
        refusedAt(() -> framed("60.005"), "frameWidthMm");
        refusedAt(() -> framed("2000.01"), "frameWidthMm");
        refusedAt(() -> framed("0"), "frameWidthMm");
    }

    @Test
    void anExceptionOverridesItsCellFieldByField() {
        PrintCellValues cell = framed("60");
        PrintCellValues override = new PrintCellValues(1, mm("50"), null, null, null, null, null, null, mm("2"));
        PrintCellValues merged = cell.overriddenBy(override);
        assertThat(merged.maxColours()).isEqualTo(1);
        assertThat(merged.frameWidthMm()).isEqualByComparingTo("50");
        assertThat(merged.safeTopMm()).isEqualByComparingTo("3");
        assertThat(merged.bleedMm()).isEqualByComparingTo("2");
        assertThat(cell.overriddenBy(PrintCellValues.NONE)).isEqualTo(cell);
    }

    @Test
    void aSwitchedOnExceptionWithoutItsShapesGeometryIsIncomplete() {
        // A cup cell switched on by an exception with no frame: the effective rule drops it as INCOMPLETE.
        PrintCellValues noCell = PrintCellValues.NONE.overriddenBy(PrintCellValues.NONE);
        assertThat(noCell.geometryProblem(PrintShape.CUP, PrintLayout.ONE_SIDE)).isPresent();
        assertThat(noCell.geometryProblem(PrintShape.CUP, PrintLayout.FULL_WRAP)).isPresent();
        assertThat(noCell.isCompleteFor(PrintShape.BAG, PrintLayout.TWO_SIDES)).isTrue();
        PrintCellValues frameOnBag = new PrintCellValues(null, mm("60"), null, null, null, null, null, null, null);
        assertThat(frameOnBag.isCompleteFor(PrintShape.BAG, PrintLayout.ONE_SIDE)).isFalse();
    }

    @Test
    void framesFitTheBandOfTheTemplate() {
        // The demo 12 oz cup: band median circumference about 236 mm, band height about 98 mm.
        assertThat(framed("118").bandProblem(PrintLayout.TWO_SIDES, 236, 98)).isEmpty();
        assertThat(framed("119").bandProblem(PrintLayout.TWO_SIDES, 236, 98)).isPresent();
        assertThat(framed("200").bandProblem(PrintLayout.ONE_SIDE, 236, 98)).isEmpty();
        assertThat(framed("237").bandProblem(PrintLayout.ONE_SIDE, 236, 98)).isPresent();
        PrintCellValues tall = new PrintCellValues(null, mm("60"), mm("99"), null, null, null, null, null, null);
        assertThat(tall.bandProblem(PrintLayout.ONE_SIDE, 236, 98)).isPresent();
    }
}
