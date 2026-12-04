package com.stockflow.product.internal.domain;

import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Decision 1: which edits of a template change what customers' files are drawn on. */
class PrintFactsTest {

    private static PrintConfig template(String name, String areaName, int minDpi, boolean active, String reference,
                                        double widthMm) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "CUP-12", "CUP12-BODY", name,
                minDpi, "FULL_COLOR", List.of("image/png"), 20, null, active,
                new CupModel(90, 60, 110, 3, 6, 8, "paper-white"),
                List.of(new PrintArea("BODY", areaName, 0, 0, widthMm, 104, new PrintAreaShape.Rect(), "body")),
                reference, reference, 7);
    }

    @Test
    void labelsActivationAndTheReferenceDieLineAreNotWhatFilesAreDrawnOn() {
        PrintFacts facts = PrintFacts.of(template("Ly", "Thân", 300, true, null, 280));

        assertThat(PrintFacts.of(template("Ly mới", "Thân ly", 300, false, "print-templates/k.pdf", 280)))
                .isEqualTo(facts);
        assertThat(PrintFacts.of(template("Ly", "Thân", 600, true, null, 280))).isNotEqualTo(facts);
        assertThat(PrintFacts.of(template("Ly", "Thân", 300, true, null, 300))).isNotEqualTo(facts);
    }

    /** kltn-docs 01 §4.10 (2026-12-02): black only changes what is printed; a design in review is resubmitted. */
    @Test
    void thePrintColourIsWhatFilesAreDrawnOn() {
        PrintConfig full = template("Ly", "Thân", 300, true, null, 280);
        PrintConfig black = new PrintConfig(full.templateId(), full.productId(), full.variantId(), full.sku(),
                full.code(), full.name(), full.minDpi(), "BLACK_ONLY", full.allowedFileFormats(), full.maxFileSizeMb(),
                full.allowedFontCodes(), full.active(), full.model(), full.printAreas(), null, null, full.version());

        assertThat(PrintFacts.of(black)).isNotEqualTo(PrintFacts.of(full));
    }

    @Test
    void aPrintVersionOnlyMovesUpFromZeroOrMore() {
        assertThat(PrintFacts.next(0)).isEqualTo(1);
        assertThatThrownBy(() -> PrintFacts.next(-1)).isInstanceOf(IllegalStateException.class);
    }
}
