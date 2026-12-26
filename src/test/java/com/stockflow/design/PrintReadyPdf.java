package com.stockflow.design;

import com.stockflow.product.api.PrintArea;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

/**
 * A print file as the studio renders it for one print area under a print method with a bleed (design-3d-print plan
 * §10.0 N2): the TrimBox the area, the BleedBox and MediaBox the area grown by the bleed on every side.
 */
public final class PrintReadyPdf {

    /**
     * The bleed of every paper cup and bag cell of the starting matrix ({@code V20270410000200}): the tests' cup is a
     * paper cup printed by screen on one side.
     */
    public static final double PAPER_CUP_BLEED_MM = 3;

    private static final float PT = 72f / 25.4f;

    private PrintReadyPdf() {
    }

    /** One page trimmed to {@code widthMm} x {@code heightMm}, bleeding {@code bleedMm} round it. */
    public static byte[] bled(double widthMm, double heightMm, double bleedMm) throws Exception {
        try (var document = new PDDocument()) {
            document.addPage(page(widthMm, heightMm, bleedMm));
            return bytes(document);
        }
    }

    /** One page for each of {@code areas}, in their order: a flat face's artwork is its own rectangle. */
    public static byte[] faces(List<PrintArea> areas, double bleedMm) throws Exception {
        try (var document = new PDDocument()) {
            for (PrintArea area : areas) {
                document.addPage(page(area.widthMm(), area.heightMm(), bleedMm));
            }
            return bytes(document);
        }
    }

    private static PDPage page(double widthMm, double heightMm, double bleedMm) {
        var whole = new PDRectangle((float) -bleedMm * PT, (float) -bleedMm * PT,
                (float) (widthMm + 2 * bleedMm) * PT, (float) (heightMm + 2 * bleedMm) * PT);
        var page = new PDPage(whole);
        page.setBleedBox(whole);
        page.setTrimBox(new PDRectangle(0, 0, (float) widthMm * PT, (float) heightMm * PT));
        return page;
    }

    private static byte[] bytes(PDDocument document) throws Exception {
        var out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }

    /** {@link #bled} with the paper cup's bleed. */
    public static byte[] paperCup(double widthMm, double heightMm) throws Exception {
        return bled(widthMm, heightMm, PAPER_CUP_BLEED_MM);
    }
}
