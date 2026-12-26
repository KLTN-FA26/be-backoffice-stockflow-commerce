package com.stockflow.product.internal.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;

/** The [J] rules of c2 and c3 a print product type states a second time, and the automatic match it takes part in. */
class PrintProductTypeTest {

    @Test
    void aMaterialIsAWellFormedModelCodeListedOnce() {
        PrintProductType pet = PrintProductType.create(UUID.randomUUID(), "CUP_PET", PrintShape.CUP, "Ly nhựa PET",
                30, List.of("pet-clear"));
        assertThat(pet.materials()).containsExactly("pet-clear");
        refusedAt(() -> PrintProductType.create(UUID.randomUUID(), "CUP_X", PrintShape.CUP, "X", 0,
                List.of("PET Clear")), "materials[0]");
        // Which codes exist, and for which shape, is data (product.print_materials): the service checks it.
        assertThat(PrintProductType.create(UUID.randomUUID(), "CUP_X", PrintShape.CUP, "X", 0,
                List.of("paper-silver")).materials()).containsExactly("paper-silver");
        refusedAt(() -> PrintProductType.create(UUID.randomUUID(), "CUP_X", PrintShape.CUP, "X", 0,
                List.of("pp", "pp")), "materials[1]");
    }

    @Test
    void aCodeAndANameAsTheChecksTakeThem() {
        refusedAt(() -> PrintProductType.create(UUID.randomUUID(), "cup_pet", PrintShape.CUP, "Ly", 0, List.of()),
                "code");
        refusedAt(() -> PrintProductType.create(UUID.randomUUID(), "CUP_PET", PrintShape.CUP, "", 0, List.of()),
                "name");
    }

    @Test
    void onlyAnActiveTypeMatchesAModelByShapeAndMaterial() {
        PrintProductType paper = new PrintProductType(UUID.randomUUID(), "CUP_PAPER_WHITE", PrintShape.CUP,
                "Ly giấy trắng", 10, PrintConfigStatus.ACTIVE, 4, List.of("paper-white"));
        assertThat(paper.matches(PrintShape.CUP, "paper-white")).isTrue();
        assertThat(paper.matches(PrintShape.CUP, "kraft")).isFalse();
        assertThat(paper.matches(PrintShape.BAG, "paper-white")).isFalse();
        paper.deactivate(4);
        assertThat(paper.matches(PrintShape.CUP, "paper-white")).isFalse();
    }

    @Test
    void anEditReplacesTheMaterialsButNeverTheShapeOrCode() {
        PrintProductType bag = PrintProductType.create(UUID.randomUUID(), "BAG_KRAFT", PrintShape.BAG, "Túi kraft",
                50, List.of("kraft-brown"));
        bag.update(0, "Túi kraft nâu", 55, List.of("kraft-brown", "kraft-white"));
        assertThat(bag.materials()).containsExactlyInAnyOrder("kraft-brown", "kraft-white");
        assertThat(bag.shape()).isEqualTo(PrintShape.BAG);
        assertThat(bag.code()).isEqualTo("BAG_KRAFT");
    }

    @Test
    void theShapeOfAModelKindIsTheOneTheDatabaseFunctionGives() {
        assertThat(PrintShape.ofKind("parametric-cup")).contains(PrintShape.CUP);
        assertThat(PrintShape.ofKind("parametric-bag")).contains(PrintShape.BAG);
        assertThat(PrintShape.ofKind("parametric-box")).contains(PrintShape.BOX);
        assertThat(PrintShape.ofKind("gltf")).isEmpty();
        assertThat(PrintShape.ofKind(null)).isEmpty();
    }
}
