package com.stockflow.product.internal.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.mm;
import static com.stockflow.product.internal.domain.PrintRuleFixtures.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** The [J] rules of c5 and c6: an exception and a manual type, stated a second time. */
class PrintVariantRuleTest {

    private static final UUID VARIANT = UUID.randomUUID();
    private static final UUID SCREEN = UUID.randomUUID();

    @Test
    void aCellSwitchedOffOverridesNothing() {
        PrintVariantRule off = PrintVariantRule.switchOff(UUID.randomUUID(), VARIANT, SCREEN, PrintLayout.ONE_SIDE,
                "Thành ly quá mỏng");
        assertThat(off.allowed()).isFalse();
        assertThat(off.values().isEmpty()).isTrue();
        refusedAt(() -> off.change(0, false,
                new PrintCellValues(1, null, null, null, null, null, null, null, null), "Thành ly quá mỏng"),
                "allowed");
    }

    @Test
    void anExceptionAlwaysHasATrimmedReason() {
        for (String reason : new String[] {null, "", "   ", " khung hẹp", "khung hẹp "}) {
            refusedAt(() -> PrintVariantRule.allow(UUID.randomUUID(), VARIANT, SCREEN, PrintLayout.ONE_SIDE,
                    PrintCellValues.NONE, reason), "reason");
        }
        refusedAt(() -> PrintVariantRule.switchOff(UUID.randomUUID(), VARIANT, SCREEN, PrintLayout.ONE_SIDE,
                "x".repeat(201)), "reason");
    }

    @Test
    void anExceptionMaySwitchACellOnWithValuesTheCellLacks() {
        PrintVariantRule on = PrintVariantRule.allow(UUID.randomUUID(), VARIANT, SCREEN, PrintLayout.ONE_SIDE,
                new PrintCellValues(null, mm("50"), null, null, null, null, null, null, null), "Khung hẹp");
        on.change(0, false, PrintCellValues.NONE, "Ngừng in một mặt");
        assertThat(on.allowed()).isFalse();
        assertThat(on.reason()).isEqualTo("Ngừng in một mặt");
    }

    @Test
    void aManualTypeAgreesWithTheShapeOfEveryTemplateModel() {
        PrintProductType bag = PrintProductType.create(UUID.randomUUID(), "BAG_KRAFT_BROWN", PrintShape.BAG,
                "Túi kraft nâu", 50, List.of("kraft-brown"));
        PrintProductType cup = PrintProductType.create(UUID.randomUUID(), "CUP_PAPER_WHITE", PrintShape.CUP,
                "Ly giấy trắng", 10, List.of("paper-white"));
        refusedAt(() -> PrintVariantType.choose(UUID.randomUUID(), VARIANT, bag, List.of(PrintShape.CUP)),
                "printProductTypeId");
        PrintVariantType chosen = PrintVariantType.choose(UUID.randomUUID(), VARIANT, cup, List.of(PrintShape.CUP));
        assertThat(chosen.printProductTypeId()).isEqualTo(cup.id());
        refusedAt(() -> chosen.moveTo(0, bag, List.of(PrintShape.CUP)), "printProductTypeId");
        // A variant with no template yet may go to any type.
        assertThatCode(() -> chosen.moveTo(0, bag, List.of())).doesNotThrowAnyException();
        assertThat(chosen.printProductTypeId()).isEqualTo(bag.id());
    }
}
