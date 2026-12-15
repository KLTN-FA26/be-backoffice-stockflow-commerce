package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.framed;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.mm;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.refusedAt;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.screen;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.spec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The [J] rules of c1 and c4 a print method and its cells state a second time (ck_print_methods_*, uk_..._cell). */
class PrintMethodTest {

    private static final UUID CUP_PET = UUID.randomUUID();
    private static final UUID BAG = UUID.randomUUID();

    @Test
    void aCodeIsCapitalsDigitsAndUnderscoresAndStartsWithALetter() {
        assertThat(PrintMethod.create(UUID.randomUUID(), "DRY_OFFSET", screen()).code()).isEqualTo("DRY_OFFSET");
        for (String code : List.of("screen", "1SCREEN", "S", "SCREEN-2", "A23456789012345678901234567890123")) {
            refusedAt(() -> PrintMethod.create(UUID.randomUUID(), code, screen()), "code");
        }
    }

    @Test
    void theColourLimitIsOneToTwelve() {
        refusedAt(() -> spec(PrintInkMode.SPOT, 0, false, false, false), "maxColours");
        refusedAt(() -> spec(PrintInkMode.SPOT, 13, false, false, false), "maxColours");
        assertThat(spec(PrintInkMode.SPOT, 12, false, false, false).maxColours()).isEqualTo(12);
    }

    @Test
    void processColourNeedsFourPlates() {
        refusedAt(() -> spec(PrintInkMode.PROCESS, 3, false, false, false), "inkMode", "maxColours");
        refusedAt(() -> spec(PrintInkMode.PROCESS_SPOT, 3, false, false, false), "inkMode", "maxColours");
        assertThat(spec(PrintInkMode.PROCESS, 4, false, false, false).inkMode()).isEqualTo(PrintInkMode.PROCESS);
    }

    @Test
    void whiteCountsOrUnderlaysOnlyWithWhiteInk() {
        refusedAt(() -> spec(PrintInkMode.SPOT, 2, false, true, false), "whiteInk", "whiteCounts");
        refusedAt(() -> spec(PrintInkMode.SPOT, 2, false, false, true), "whiteInk", "whiteUnderbase");
        assertThat(spec(PrintInkMode.SPOT, 2, true, false, false).whiteInk()).isTrue();
    }

    @Test
    void aMinimumOrderQuantityIsAtLeastOnePieceAndALeadTimeOneToAYear() {
        refusedAt(() -> figures(0, null), "minOrderQuantity");
        refusedAt(() -> figures(-1, null), "minOrderQuantity");
        refusedAt(() -> figures(null, 0), "leadTimeDays");
        refusedAt(() -> figures(null, 366), "leadTimeDays");
        PrintMethodSpec declared = figures(1, 365);
        assertThat(declared.minOrderQuantity()).isEqualTo(1);
        assertThat(declared.leadTimeDays()).isEqualTo(365);
        PrintMethodSpec undeclared = figures(null, null);
        assertThat(undeclared.minOrderQuantity()).as("not declared").isNull();
        assertThat(undeclared.leadTimeDays()).isNull();
        assertThat(screen().minOrderQuantity()).as("the short constructor declares neither").isNull();
    }

    @Test
    void theFiguresAreInTheHistoryRowButNotInTheFingerprint() {
        PrintMethod method = PrintMethod.create(UUID.randomUUID(), "SCREEN", figures(1000, 5));
        assertThat(PrintRuleRows.of(method)).containsEntry("minOrderQuantity", 1000).containsEntry("leadTimeDays", 5);
        PrintMethod other = PrintMethod.create(UUID.randomUUID(), "SCREEN", figures(5000, 9));
        assertThat(PrintRuleRows.of(method)).isNotEqualTo(PrintRuleRows.of(other));
    }

    private static PrintMethodSpec figures(Integer minOrderQuantity, Integer leadTimeDays) {
        return new PrintMethodSpec("X", PrintInkMode.SPOT, 2, false, false, false, PrintToneMode.SOLID, mm("0.2"),
                mm("6"), mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK, TaperedCupArtwork.FLAT_DEVELOPED, null, 0,
                minOrderQuantity, leadTimeDays);
    }

    @Test
    void thresholdsAreAboveZeroWithTwoDecimalsAtMost() {
        refusedAt(() -> new PrintMethodSpec("X", PrintInkMode.SPOT, 2, false, false, false, PrintToneMode.SOLID,
                mm("0"), mm("6"), mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK, TaperedCupArtwork.FLAT_DEVELOPED,
                null, 0), "minLineMm");
        refusedAt(() -> new PrintMethodSpec("X", PrintInkMode.SPOT, 2, false, false, false, PrintToneMode.SOLID,
                mm("0.125"), mm("6"), mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK,
                TaperedCupArtwork.FLAT_DEVELOPED, null, 0), "minLineMm");
        refusedAt(() -> new PrintMethodSpec("X", PrintInkMode.SPOT, 2, false, false, false, PrintToneMode.SOLID,
                mm("0.1"), null, mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK, TaperedCupArtwork.FLAT_DEVELOPED,
                null, 0), "minTextPt");
    }

    @Test
    void nameAndCustomerNoteAreTrimmedText() {
        refusedAt(() -> new PrintMethodSpec(" In lụa", PrintInkMode.SPOT, 2, false, false, false,
                PrintToneMode.SOLID, mm("0.1"), mm("6"), mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK,
                TaperedCupArtwork.FLAT_DEVELOPED, null, 0), "name");
        refusedAt(() -> new PrintMethodSpec("In lụa", PrintInkMode.SPOT, 2, false, false, false,
                PrintToneMode.SOLID, mm("0.1"), mm("6"), mm("0.2"), mm("8"), false, OverLimitPolicy.BLOCK,
                TaperedCupArtwork.FLAT_DEVELOPED, "   ", 0), "customerNote");
    }

    @Test
    void anEditBasedOnAnOlderReadIsRefused() {
        PrintMethod method = new PrintMethod(UUID.randomUUID(), "SCREEN", screen(), PrintConfigStatus.ACTIVE, 3,
                List.of());
        assertThatThrownBy(() -> method.update(2, screen()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        method.deactivate(3);
        assertThat(method.isActive()).isFalse();
        assertThat(method.code()).isEqualTo("SCREEN");
    }

    @Test
    void oneCellPerTypeAndLayoutAndAnEditKeepsTheCellsId() {
        PrintMethod method = PrintMethod.create(UUID.randomUUID(), "SCREEN", screen());
        UUID cellId = UUID.randomUUID();
        method.putCell(cellId, CUP_PET, PrintShape.CUP, PrintLayout.ONE_SIDE, framed("60"), 0);
        PrintMethodRule edited = method.putCell(UUID.randomUUID(), CUP_PET, PrintShape.CUP, PrintLayout.ONE_SIDE,
                framed("70"), 0);

        assertThat(edited.id()).isEqualTo(cellId);
        assertThat(method.cells()).singleElement().satisfies(cell ->
                assertThat(cell.values().frameWidthMm()).isEqualByComparingTo("70"));
        refusedAt(() -> new PrintMethod(UUID.randomUUID(), "SCREEN", screen(), PrintConfigStatus.ACTIVE, 0,
                List.of(new PrintMethodRule(UUID.randomUUID(), CUP_PET, PrintShape.CUP, PrintLayout.ONE_SIDE,
                                framed("60"), 0),
                        new PrintMethodRule(UUID.randomUUID(), CUP_PET, PrintShape.CUP, PrintLayout.ONE_SIDE,
                                framed("50"), 0))), "printLayout");
    }

    @Test
    void aCellIsRemovedToSwitchItsCombinationOff() {
        PrintMethod method = PrintMethod.create(UUID.randomUUID(), "SCREEN", screen());
        method.putCell(UUID.randomUUID(), BAG, PrintShape.BAG, PrintLayout.ONE_SIDE, PrintRuleFixtures.flat(), 0);
        method.removeCell(BAG, PrintLayout.ONE_SIDE);
        assertThat(method.cell(BAG, PrintLayout.ONE_SIDE)).isEmpty();
        refusedAt(() -> method.removeCell(BAG, PrintLayout.ONE_SIDE), "printLayout");
    }

    @Test
    void aCellsColourLimitFallsBackToTheMethods() {
        PrintMethod method = PrintMethod.create(UUID.randomUUID(), "SCREEN", screen());
        PrintMethodRule inherits = method.putCell(UUID.randomUUID(), CUP_PET, PrintShape.CUP, PrintLayout.ONE_SIDE,
                framed("60"), 0);
        PrintMethodRule own = method.putCell(UUID.randomUUID(), CUP_PET, PrintShape.CUP, PrintLayout.TWO_SIDES,
                new PrintCellValues(2, mm("60"), null, null, null, mm("3"), mm("3"), mm("3"), mm("0")), 0);
        assertThat(method.maxColoursOf(inherits)).isEqualTo(3);
        assertThat(method.maxColoursOf(own)).isEqualTo(2);
    }
}
