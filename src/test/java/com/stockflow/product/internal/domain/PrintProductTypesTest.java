package com.stockflow.product.internal.domain;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The print product type of a variant for the margin policy ({@link VariantPrintTypes}, ADR-0021): the print options'
 * rule, except that a manual type the options cannot use is still the variant's type.
 */
class PrintProductTypesTest {

    private static final Map<String, Object> PAPER_CUP = Map.of("kind", "parametric-cup", "material", "paper-white");

    private PrintProductType paperCup;
    private PrintProductType kraftCup;
    private PrintProductType bag;
    private final UUID template = UUID.randomUUID();
    private final UUID variant = UUID.randomUUID();

    @BeforeEach
    void types() {
        paperCup = PrintProductType.create(UUID.randomUUID(), "CUP_PAPER_WHITE", PrintShape.CUP, "Ly giấy trắng", 10,
                List.of("paper-white"));
        kraftCup = PrintProductType.create(UUID.randomUUID(), "CUP_KRAFT", PrintShape.CUP, "Ly kraft", 20,
                List.of("kraft"));
        bag = PrintProductType.create(UUID.randomUUID(), "BAG_KRAFT_BROWN", PrintShape.BAG, "Túi kraft", 50,
                List.of("kraft-brown"));
    }

    private VariantPrintTypes rule() {
        return new VariantPrintTypes(List.of(paperCup, kraftCup, bag));
    }

    private TemplatePrintFacts facts(Map<String, Object> model) {
        return TemplatePrintFacts.of(template, variant, model);
    }

    @Test
    @DisplayName("No manual type: the ACTIVE type matching the active template's shape and material")
    void automatic() {
        assertThat(rule().typeOf(facts(PAPER_CUP), null)).contains(paperCup);
    }

    @Test
    @DisplayName("A manual type wins over the automatic match")
    void manual() {
        assertThat(rule().typeOf(facts(PAPER_CUP), kraftCup.id())).contains(kraftCup);
    }

    @Test
    @DisplayName("An INACTIVE manual type is still the variant's type: the caller skips its pair, never falls back")
    void inactiveManual() {
        kraftCup.deactivate(kraftCup.version());
        assertThat(rule().typeOf(facts(PAPER_CUP), kraftCup.id())).contains(kraftCup);
        assertThat(rule().typeOf(facts(PAPER_CUP), kraftCup.id()).orElseThrow().isActive()).isFalse();
    }

    @Test
    @DisplayName("A manual type of the other shape is still the one chosen")
    void otherShapeManual() {
        assertThat(rule().typeOf(facts(PAPER_CUP), bag.id())).contains(bag);
    }

    @Test
    @DisplayName("No template: only the manual type, if any; no model or no matching ACTIVE type: none")
    void none() {
        assertThat(rule().typeOf(null, null)).isEmpty();
        assertThat(rule().typeOf(null, bag.id())).contains(bag);
        assertThat(rule().typeOf(facts(null), null)).isEmpty();
        assertThat(rule().typeOf(facts(Map.of("kind", "parametric-cup", "material", "pet-clear")), null)).isEmpty();
        paperCup.deactivate(paperCup.version());
        assertThat(rule().typeOf(facts(PAPER_CUP), null)).as("an INACTIVE type is never matched").isEmpty();
    }
}
