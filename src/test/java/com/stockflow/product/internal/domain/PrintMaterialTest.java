package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static com.stockflow.product.internal.domain.PrintRuleFixtures.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A print material as the checks of {@code product.print_materials} take it (product owner, 2026-12-20). */
class PrintMaterialTest {

    private static PrintMaterial kraft() {
        return PrintMaterial.create(UUID.randomUUID(), "kraft-black", PrintShape.CUP, "Kraft đen",
                PrintMaterialTone.DARK, "Màu in sẽ tối hơn.", 70);
    }

    @Test
    void aNewMaterialIsActiveWithItsCodeShapeBaseAndNote() {
        PrintMaterial material = kraft();
        assertThat(material.isActive()).isTrue();
        assertThat(material.code()).isEqualTo("kraft-black");
        assertThat(material.shape()).isEqualTo(PrintShape.CUP);
        assertThat(material.tone()).isEqualTo(PrintMaterialTone.DARK);
        assertThat(material.customerNote()).isEqualTo("Màu in sẽ tối hơn.");
    }

    @Test
    void theCodeIsWhatAModelNamesAfterStockColon() {
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "Kraft Black", PrintShape.CUP, "X",
                PrintMaterialTone.DARK, null, 0), "code");
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "a".repeat(33), PrintShape.CUP, "X",
                PrintMaterialTone.DARK, null, 0), "code");
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "kraft-black", null, "X",
                PrintMaterialTone.DARK, null, 0), "shape");
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "kraft-black", PrintShape.CUP, "X", null, null, 0),
                "tone");
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "kraft-black", PrintShape.CUP, " Kraft",
                PrintMaterialTone.DARK, null, 0), "name");
        refusedAt(() -> PrintMaterial.create(UUID.randomUUID(), "kraft-black", PrintShape.CUP, "Kraft",
                PrintMaterialTone.DARK, "x".repeat(PrintMaterial.NOTE_MAX + 1), 0), "customerNote");
    }

    @Test
    void anEditKeepsCodeAndShapeAndChecksTheVersionRead() {
        PrintMaterial material = kraft();
        material.update(0, "Giấy kraft đen", PrintMaterialTone.OTHER, null, 5);
        assertThat(material.name()).isEqualTo("Giấy kraft đen");
        assertThat(material.tone()).isEqualTo(PrintMaterialTone.OTHER);
        assertThat(material.customerNote()).isNull();
        assertThat(material.code()).isEqualTo("kraft-black");
        assertThatThrownBy(() -> material.deactivate(3)).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK));
        material.deactivate(0);
        assertThat(material.isActive()).isFalse();
    }
}
