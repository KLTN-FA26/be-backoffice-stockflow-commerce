package com.stockflow.common.label;

import com.stockflow.common.label.LabelDrawing.Cell;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.List;

/**
 * The shipping label of one outbound carton (team plan 4C-6; kltn-docs 08 §4.3 step 6), stuck next to the carton's LPN
 * label: one 100 x 150 mm page per carton, the common 4 x 6 inch thermal label, which an office printer also prints on
 * A6. It says what the docs list: the order, the LPN as a Code 128 barcode and a QR code - the code loading and the
 * handover scan, since the carton's code from here on is its LPN - the SKU and the units it holds, its weight and
 * volumetric weight and size, the recipient, their phone and delivery address, the warehouse that ships it and takes it
 * back, and "do not rotate" when the carton may not be turned. The label code and version say which print this is: a
 * reprint goes up a version and voids the one before (08 BR-08).
 *
 * <p>Drawn with the primitives of {@link CodeLabelSheet} ({@link LabelDrawing}, {@link LabelFonts}): the same vector
 * barcodes and the same embedded fonts that draw Vietnamese names and addresses. Captions are bilingual, Vietnamese
 * first (owner decision RTM-LABELLANG, 2026-11-19: bilingual Vietnamese - English): the warehouse and the carrier's crew read
 * Vietnamese, the English half keeps the usual parcel wording. Each half comes from its message bundle
 * ({@code label.shipping.*}), so no Vietnamese lives in this class. Names and addresses are printed as the order has them. Knows nothing about persistence: callers
 * render after the read-only transaction that chose the cartons has ended.</p>
 */
public final class ShippingLabelSheet {

    private static final double PAGE_WIDTH_MM = 100;
    private static final double PAGE_HEIGHT_MM = 150;
    private static final double PADDING_MM = 4;
    private static final double QR_SIDE_MM = 24;
    private static final double BARCODE_HEIGHT_MM = 20;
    private static final double RULE_MM = 0.3;
    private static final float LINE_SPACING = 1.3f;

    // Captions, Vietnamese / English (RTM-LABELLANG), from the message bundles: label.shipping.*, printed "<vi> / <en>".
    static final String ORDER = caption("order");
    static final String LABEL_VERSION = "%s  ·  " + caption("version") + " v%d";
    static final String SHIP_TO = caption("ship-to");
    static final String FROM = caption("from");
    static final String SKU = caption("sku") + "  ";
    static final String QUANTITY = caption("quantity") + "  %d";
    static final String WEIGHT = caption("weight") + "  %s kg";
    static final String DIM_WEIGHT = caption("dim-weight") + "  %s kg";
    static final String SIZE = caption("size") + "  %s x %s x %s cm";
    static final String DO_NOT_ROTATE = caption("do-not-rotate");
    /** The LPN, as a small line of text only; "LPN" is the same word in both languages. */
    static final String LPN_LINE = "LPN: %s";

    /**
     * One carton's label. {@code lpn} is [A-Z0-9-], what both symbols carry; every other text is free and made drawable
     * here. Measures are in cm and kg as the carton row stores them.
     *
     * @param labelBarcode  {@code <labelCode>-V<labelVersion>}: what the QR code and the Code 128 barcode carry, and the
     *                      big text under the barcode - the code loading and the handover scan (owner decision LC-MA)
     * @param lpn           printed small, as text only, with no barcode of its own: the label is scanned, not the LPN
     * @param labelVersion 1 for the first print, up by one per reprint
     */
    public record ShippingLabel(String orderNumber, String lpn, String labelCode, String labelBarcode, int labelVersion,
                                String sku,
                                int quantity, BigDecimal weightKg, BigDecimal dimWeightKg, BigDecimal lengthCm,
                                BigDecimal widthCm, BigDecimal heightCm, boolean rotatable, String recipientName,
                                String recipientPhone, String deliveryAddress, String senderName,
                                String senderAddress) {
    }

    private ShippingLabelSheet() {
    }

    private static String caption(String key) {
        return LabelCaptions.bilingual("label.shipping." + key);
    }

    /**
     * @return the PDF, one page per label, in the given order
     * @throws IllegalArgumentException when there is no label; every caller's service refuses that case first
     */
    public static byte[] render(LabelFonts fonts, List<ShippingLabel> labels) {
        if (labels.isEmpty()) {
            throw new IllegalArgumentException("A label sheet needs at least one label");
        }
        try (PDDocument document = new PDDocument()) {
            PDFont bold = PDType0Font.load(document, new ByteArrayInputStream(fonts.bold()), true);
            PDFont regular = PDType0Font.load(document, new ByteArrayInputStream(fonts.regular()), true);
            PDRectangle size = new PDRectangle(LabelDrawing.points(PAGE_WIDTH_MM), LabelDrawing.points(PAGE_HEIGHT_MM));
            for (ShippingLabel label : labels) {
                PDPage page = new PDPage(size);
                document.addPage(page);
                try (PDPageContentStream out = new PDPageContentStream(document, page)) {
                    new Drawing(out, fonts, bold, regular).draw(label);
                }
            }
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not render shipping labels", e);
        }
    }

    /** One page being drawn, top to bottom; {@code y} is the next free position from the top, in mm. */
    private static final class Drawing {

        private final PDPageContentStream out;
        private final LabelFonts fonts;
        private final PDFont bold;
        private final PDFont regular;
        private final Cell cell = new Cell(0, 0, PAGE_WIDTH_MM, PAGE_HEIGHT_MM, PAGE_HEIGHT_MM);
        private final double left = PADDING_MM;
        private final double width = PAGE_WIDTH_MM - 2 * PADDING_MM;
        private double y = PADDING_MM;

        Drawing(PDPageContentStream out, LabelFonts fonts, PDFont bold, PDFont regular) {
            this.out = out;
            this.fonts = fonts;
            this.bold = bold;
            this.regular = regular;
        }

        void draw(ShippingLabel label) throws IOException {
            // The order and which print this is, beside the QR code of the LPN.
            double textWidth = width - QR_SIDE_MM - 2;
            LabelDrawing.qr(out, cell, label.labelBarcode(), left + width - QR_SIDE_MM, y, QR_SIDE_MM);
            line(regular, 7, ORDER, textWidth);
            fitted(bold, 15, 9, label.orderNumber(), textWidth);
            line(regular, 7, LABEL_VERSION.formatted(label.labelCode(), label.labelVersion()), textWidth);
            y = Math.max(y, PADDING_MM + QR_SIDE_MM) + 1.5;
            rule();

            line(bold, 8, SHIP_TO, width);
            line(bold, 11, label.recipientName(), width);
            line(regular, 9, label.recipientPhone(), width);
            wrapped(regular, 9, label.deliveryAddress(), width, 4);
            rule();

            line(bold, 7, FROM, width);
            line(regular, 8, label.senderName(), width);
            wrapped(regular, 8, label.senderAddress(), width, 2);
            rule();

            line(bold, 11, SKU + nullToEmpty(label.sku()), width);
            line(regular, 9, QUANTITY.formatted(label.quantity()), width);
            line(regular, 9, WEIGHT.formatted(plain(label.weightKg())), width);
            line(regular, 9, DIM_WEIGHT.formatted(plain(label.dimWeightKg())), width);
            line(regular, 9, SIZE.formatted(plain(label.lengthCm()), plain(label.widthCm()),
                    plain(label.heightCm())), width);
            if (!label.rotatable()) {
                y += 1.5;
                box(DO_NOT_ROTATE);
            }

            // The LPN, small, with no barcode: it is only for the eye (owner decision LC-MA).
            y += 1;
            line(regular, 7, LPN_LINE.formatted(label.lpn()), width);

            // The label's code across the bottom: what loading and the handover scan, and the full code in big letters
            // under it, for the person who must type it when the barcode is damaged.
            double barTop = PAGE_HEIGHT_MM - PADDING_MM - BARCODE_HEIGHT_MM - 6;
            LabelDrawing.barcode(out, cell, label.labelBarcode(), left, barTop, width, BARCODE_HEIGHT_MM);
            float size = LabelDrawing.fittingSize(bold, label.labelBarcode(), width, 14, 7, 0.5f);
            double textWidth2 = LabelDrawing.widthMm(bold, label.labelBarcode(), size);
            LabelDrawing.text(out, cell, bold, size, label.labelBarcode(), left + (width - textWidth2) / 2,
                    PAGE_HEIGHT_MM - PADDING_MM - 1);
        }

        private void line(PDFont font, float size, String text, double maxWidth) throws IOException {
            String drawn = LabelDrawing.cut(font, fonts.drawable(nullToEmpty(text)), maxWidth * LabelDrawing.CONTEXT_POINTS
                    / size);
            write(font, size, drawn);
        }

        private void fitted(PDFont font, float max, float min, String text, double maxWidth) throws IOException {
            String drawn = fonts.drawable(nullToEmpty(text));
            float size = LabelDrawing.fittingSize(font, drawn, maxWidth, max, min, 0.5f);
            write(font, size, drawn);
        }

        /** Greedy word wrap into at most {@code lines} lines; what does not fit is cut with an ellipsis. */
        private void wrapped(PDFont font, float size, String text, double maxWidth, int lines) throws IOException {
            for (String row : LabelDrawing.wrap(font, fonts.drawable(nullToEmpty(text)), maxWidth, size, lines)) {
                write(font, size, row);
            }
        }

        private void write(PDFont font, float size, String text) throws IOException {
            double baseline = y + LabelDrawing.ascentMm(font, size);
            LabelDrawing.text(out, cell, font, size, text, left, baseline);
            y += LabelDrawing.millimetres(size * LINE_SPACING);
        }

        private void rule() throws IOException {
            y += 1;
            cell.rect(out, left, y, width, RULE_MM);
            out.fill();
            y += 2;
        }

        private void box(String text) throws IOException {
            float size = 12;
            double textWidth = LabelDrawing.widthMm(bold, fonts.drawable(text), size);
            double height = LabelDrawing.millimetres(size * LINE_SPACING) + 2;
            double boxWidth = textWidth + 6;
            cell.rect(out, left, y, boxWidth, RULE_MM * 2);
            cell.rect(out, left, y + height, boxWidth, RULE_MM * 2);
            cell.rect(out, left, y, RULE_MM * 2, height);
            cell.rect(out, left + boxWidth, y, RULE_MM * 2, height + RULE_MM * 2);
            out.fill();
            LabelDrawing.text(out, cell, bold, size, fonts.drawable(text), left + 3,
                    y + 1 + LabelDrawing.ascentMm(bold, size));
            y += height + 2;
        }

        private static String plain(BigDecimal value) {
            return value == null ? "-" : value.stripTrailingZeros().toPlainString();
        }

        private static String nullToEmpty(String text) {
            return text == null ? "" : text;
        }
    }
}
