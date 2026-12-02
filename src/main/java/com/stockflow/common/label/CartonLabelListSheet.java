package com.stockflow.common.label;

import com.stockflow.common.label.LabelDrawing.Cell;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import static com.stockflow.common.label.CompanyPaper.INK;
import static com.stockflow.common.label.CompanyPaper.LINE;
import static com.stockflow.common.label.CompanyPaper.M;
import static com.stockflow.common.label.CompanyPaper.MUTED;
import static com.stockflow.common.label.CompanyPaper.W;
import static com.stockflow.common.label.CompanyPaper.color;
import static com.stockflow.common.label.LabelDrawing.centredBarcode;
import static com.stockflow.common.label.LabelDrawing.cut;
import static com.stockflow.common.label.LabelDrawing.fittingSize;
import static com.stockflow.common.label.LabelDrawing.qr;
import static com.stockflow.common.label.LabelDrawing.squeezedText;
import static com.stockflow.common.label.LabelDrawing.text;

/**
 * The print-all sheet of a check session (owner decision LC-SHEET-0212), set like the pick sheet ({@link PickSheet}): an
 * A4 paper with one row per carton - its LPN on the LEFT, the code its shipping label carries on the RIGHT - each as a
 * QR code, text and a Code 128 barcode, so the worker can scan the LPN and then the label's code from the paper when a
 * label is torn. It sits beside the per-carton 100 x 150 mm labels ({@link ShippingLabelSheet}), it does not replace
 * them. Captions come from the message bundles ({@code label.carton-sheet.*}). Knows nothing about persistence.
 */
public final class CartonLabelListSheet {

    /** One carton: its LPN, the code of its label ({@code <label code>-V<version>}), what it holds. */
    public record Row(String lpn, String labelBarcode, String sku, int quantity) {
    }

    private static final double H = CompanyPaper.H;
    private static final double ROW = 30;
    private static final double TOP = 40;
    private static final double BOTTOM = H - 18;
    private static final double[] COL = {10, 80, 80, 12};

    private CartonLabelListSheet() {
    }

    /** @throws IllegalArgumentException when there is no row; the caller's service refuses that case first */
    public static byte[] render(LabelFonts fonts, String orderNumber, String taskNumber, String warehouse,
                                List<Row> rows) {
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("A carton label sheet needs at least one carton");
        }
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            PDFont regular = PDType0Font.load(document, new ByteArrayInputStream(fonts.regular()));
            PDFont bold = PDType0Font.load(document, new ByteArrayInputStream(fonts.bold()));
            Cell page = new Cell(0, 0, W, H, H);
            List<PDPage> pages = new ArrayList<>();
            int next = 0;
            while (next < rows.size()) {
                PDPage sheet = new PDPage(PDRectangle.A4);
                document.addPage(sheet);
                pages.add(sheet);
                try (PDPageContentStream out = new PDPageContentStream(document, sheet)) {
                    color(out, INK);
                    text(out, page, bold, 15, caption("title"), M, M + 6);
                    color(out, MUTED);
                    String about = caption("about", orderNumber, taskNumber == null ? "-" : taskNumber,
                            warehouse == null ? "-" : warehouse);
                    text(out, page, regular, 8.4f, cut(regular, fonts.drawable(about), W - 2 * M, 8.4f), M, M + 12);
                    text(out, page, regular, 7.4f, cut(regular, caption("hint"), W - 2 * M, 7.4f), M, M + 17);
                    double top = header(out, page, bold, TOP - 8);
                    while (next < rows.size() && top + ROW <= BOTTOM) {
                        row(out, page, fonts, regular, bold, rows.get(next), next + 1, top);
                        top += ROW;
                        color(out, LINE);
                        page.rect(out, M, top - 0.15, W - 2 * M, 0.15);
                        out.fill();
                        next++;
                    }
                }
            }
            for (int p = 0; p < pages.size(); p++) {
                try (PDPageContentStream out = new PDPageContentStream(document, pages.get(p),
                        PDPageContentStream.AppendMode.APPEND, true)) {
                    CompanyPaper.footer(out, page, regular, fonts.drawable(caption("footer", orderNumber)), p + 1,
                            pages.size());
                }
            }
            document.getDocumentInformation().setTitle(caption("title") + " " + orderNumber);
            document.save(bytes);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not draw the carton label sheet of " + orderNumber, e);
        }
    }

    private static double header(PDPageContentStream out, Cell page, PDFont bold, double top) throws IOException {
        color(out, INK);
        page.rect(out, M, top, W - 2 * M, 8);
        out.fill();
        color(out, Color.WHITE);
        String[] heads = {"#", caption("col.lpn"), caption("col.label"), caption("col.count")};
        double x = M;
        for (int k = 0; k < heads.length; k++) {
            text(out, page, bold, 6.8f, cut(bold, heads[k], COL[k] - 2, 6.8f), x + 2, top + 5.3);
            x += COL[k];
        }
        return top + 8;
    }

    private static void row(PDPageContentStream out, Cell page, LabelFonts fonts, PDFont regular, PDFont bold, Row row,
                            int number, double top) throws IOException {
        double x = M;
        color(out, MUTED);
        text(out, page, bold, 9, String.valueOf(number), x + 2, top + 6);
        x += COL[0];
        x = code(out, page, bold, row.lpn(), x, top, COL[1]);
        x = code(out, page, bold, row.labelBarcode(), x, top, COL[2]);
        color(out, INK);
        String units = row.quantity() + "";
        text(out, page, bold, 8.2f, cut(bold, fonts.drawable(row.sku()), COL[3] + 8, 8.2f), x - COL[3] - 6, top + 6);
        text(out, page, regular, 8, units, x - COL[3] - 6, top + 10.5);
    }

    /** A code as a QR at the left, its text above and its barcode under, inside a cell {@code width} wide. */
    private static double code(PDPageContentStream out, Cell page, PDFont bold, String code, double x, double top,
                               double width) throws IOException {
        color(out, Color.BLACK);
        qr(out, page, code, x + 3, top + 3, 22);
        double textLeft = x + 28;
        double textWidth = width - 31;
        color(out, INK);
        squeezedText(out, page, bold, fittingSize(bold, code, textWidth, 11.5f, 6.5f, 0.25f), code, textLeft, top + 8,
                textWidth);
        color(out, Color.BLACK);
        centredBarcode(out, page, code, textLeft, top + 13.5, textWidth, 11);
        return x + width;
    }

    private static String caption(String key, Object... arguments) {
        return CompanyPaper.format("label.carton-sheet." + key, arguments);
    }
}
