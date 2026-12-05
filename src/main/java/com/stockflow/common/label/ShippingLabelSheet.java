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
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The shipping label of one outbound carton (team plan 4C-6; kltn-docs 08 §4.3 step 6; WF04 document set 05/12/2026),
 * stuck next to the carton's LPN label: one 100 x 150 mm page per carton, the common 4 x 6 inch thermal label. Top to
 * bottom: the sender, the recipient (name, address, phone), the big "GIAO ĐẾN ward / province" beside the QR code, the
 * big "n CÁI / THÙNG", the ISO 780 "this way up" symbol with its words (only for a carton that may not be turned), the
 * SKU and its name, the lot, size and gross weight ("KL cả bì"), "Sản xuất tại Việt Nam", and across the bottom the
 * Code 128 barcode of the label code with the LPN under it. There is no "carton x of N": the total is on the handover
 * and delivery papers.
 *
 * <p>Every text is measured with the embedded font: it is shrunk, then wrapped, then (only at its smallest size) cut with
 * an ellipsis, and when the sum of the blocks is taller than the room above the barcode the whole text is scaled
 * down, so no text overlaps another or a symbol whatever a customer typed; the symbols never change size. Captions are
 * bilingual, Vietnamese first (owner decision RTM-LABELLANG), from the message bundles ({@code label.shipping.*}); the
 * short "Lô" and "KL cả bì" of the goods line are Vietnamese only, as the approved mock has them.
 * Knows nothing about persistence.</p>
 */
public final class ShippingLabelSheet {

    private static final double PAGE_WIDTH_MM = 100;
    private static final double PAGE_HEIGHT_MM = 150;
    private static final double PADDING_MM = 4;
    static final double QR_SIDE_MM = 24;
    static final double BARCODE_HEIGHT_MM = 20;
    private static final double LPN_BAND_MM = 3.6;
    private static final double CODE_TEXT_BAND_MM = 6;
    /** Top of the barcode: the LPN line and the big code under it come below, inside the padding. */
    static final double BARCODE_TOP_MM = PAGE_HEIGHT_MM - PADDING_MM - LPN_BAND_MM - CODE_TEXT_BAND_MM
            - BARCODE_HEIGHT_MM;
    private static final double RULE_MM = 0.3;
    private static final float LINE_SPACING = 1.2f;
    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final Pattern WARD_PREFIX = Pattern.compile(
            "^(Phường|Xã|Thị trấn|Đặc khu|P\\.|X\\.|TT\\.)\\s+(.+)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DISTRICT_LIKE = Pattern.compile(
            "^(Quận|Huyện|Thị xã|Thành phố|TP\\.?|Q\\.|H\\.)\\s*.+$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static final String ORDER = caption("order");
    static final String SHIP_TO = caption("ship-to");
    static final String FROM = caption("from");
    static final String TO = caption("to");
    static final String GROSS_WEIGHT = LabelCaptions.vietnamese("label.shipping.gross-weight");
    static final String MADE_IN = caption("made-in");
    static final String LOT = LabelCaptions.vietnamese("label.shipping.lot");
    static final String UNITS_PER_CARTON = LabelCaptions.vietnamese("label.shipping.units-per-carton");
    static final String THIS_WAY_UP_VI = LabelCaptions.vietnamese("label.shipping.this-way-up");
    static final String THIS_WAY_UP_EN = LabelCaptions.english("label.shipping.this-way-up");
    /** The LPN, as a small line of text only; "LPN" is the same word in both languages. */
    static final String LPN_LINE = "LPN: %s";

    /**
     * One carton's label. {@code lpn} is [A-Z0-9-], what both symbols carry; every other text is free and made drawable
     * here. Measures are in cm and kg as the carton row stores them; {@code weightKg} is the gross weight, with the
     * packaging.
     *
     * @param labelBarcode  {@code <labelCode>-V<labelVersion>}: what the QR code and the Code 128 barcode carry, and the
     *                      big text under the barcode - the code loading and the handover scan (owner decision LC-MA)
     * @param lpn           printed small, as text only, with no barcode of its own: the label is scanned, not the LPN
     * @param productName   what the SKU is called; null when the catalogue does not know it
     * @param lotNumber     the carton's lot; null when it has none
     * @param wardName      the delivery address's ward as the order stores it; null when it has none
     * @param provinceName  the delivery address's province as the order stores it; null when it has none. When both
     *                      are null the last parts of {@code deliveryAddress} are used (see {@link #destination})
     * @param labelVersion  1 for the first print, up by one per reprint
     */
    public record ShippingLabel(String orderNumber, String lpn, String labelCode, String labelBarcode, int labelVersion,
                                String sku, String productName, String lotNumber,
                                int quantity, BigDecimal weightKg, BigDecimal lengthCm,
                                BigDecimal widthCm, BigDecimal heightCm, boolean rotatable, String recipientName,
                                String recipientPhone, String deliveryAddress, String wardName, String provinceName,
                                String senderName, String senderAddress) {
    }

    /** The big "GIAO ĐẾN" text: the ward (null when the address has none) and the province. */
    record Destination(String ward, String province) {
    }

    /** Where a symbol was drawn, in mm from the page's top-left: for the tests that keep text clear of the symbols. */
    record Box(String what, double left, double top, double width, double height) {
    }

    private ShippingLabelSheet() {
    }

    private static String caption(String key) {
        return LabelCaptions.bilingual("label.shipping." + key);
    }

    /**
     * The ward and province to print big. The structured fields of the order's address win ("Phường Chợ Quán" prints as
     * "CHỢ QUÁN": the prefix is dropped unless what is left is a number, "PHƯỜNG 5"); only an address with neither is
     * read from its text, the last comma parts: a trailing country or postal code is skipped, the last part is the
     * province, the one before it the ward when it looks like one - or any part when the address has three or more
     * - and an address with only a street and a province has no ward.
     */
    static Destination destination(String ward, String province, String address) {
        String w = blankToNull(ward);
        String p = blankToNull(province);
        if (w == null && p == null && address != null) {
            List<String> parts = new ArrayList<>();
            for (String part : address.split(",")) {
                if (!part.isBlank()) {
                    parts.add(part.strip());
                }
            }
            while (parts.size() > 1 && isCountryOrPostal(parts.get(parts.size() - 1))) {
                parts.remove(parts.size() - 1);
            }
            if (!parts.isEmpty()) {
                p = parts.get(parts.size() - 1);
                String previous = parts.size() >= 2 ? parts.get(parts.size() - 2) : null;
                if (previous != null && (WARD_PREFIX.matcher(previous).matches()
                        || parts.size() >= 3 || DISTRICT_LIKE.matcher(previous).matches())) {
                    w = previous;
                }
            }
        }
        if (w != null) {
            var m = WARD_PREFIX.matcher(w);
            if (m.matches() && !m.group(2).strip().chars().allMatch(Character::isDigit)) {
                w = m.group(2).strip();
            }
        }
        return new Destination(upper(w), upper(p));
    }

    private static boolean isCountryOrPostal(String part) {
        String t = part.strip().toLowerCase(VI);
        return t.equals("vn") || t.equals("việt nam") || t.equals("viet nam") || t.equals("vietnam")
                || t.chars().allMatch(Character::isDigit);
    }

    private static String upper(String text) {
        return text == null ? null : text.toUpperCase(VI);
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text.strip();
    }

    /**
     * @return the PDF, one page per label, in the given order
     * @throws IllegalArgumentException when there is no label; every caller's service refuses that case first
     */
    public static byte[] render(LabelFonts fonts, List<ShippingLabel> labels) {
        return render(fonts, labels, null);
    }

    /** {@link #render(LabelFonts, List)}, also telling where the symbols went: one list per page, when asked. */
    static byte[] render(LabelFonts fonts, List<ShippingLabel> labels, List<List<Box>> symbolsPerPage) {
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
                    List<Box> symbols = new ArrayList<>();
                    new Drawing(out, fonts, bold, regular, symbols).draw(label);
                    if (symbolsPerPage != null) {
                        symbolsPerPage.add(symbols);
                    }
                }
            }
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not render shipping labels", e);
        }
    }

    /**
     * One page being drawn, top to bottom; {@code y} is the next free position from the top, in mm. The text part is
     * laid out twice or more: dry (nothing written) at a scale, from 1 down, until it ends above the barcode.
     */
    private static final class Drawing {

        private final PDPageContentStream out;
        private final LabelFonts fonts;
        private final PDFont bold;
        private final PDFont regular;
        private final List<Box> symbols;
        private final Cell cell = new Cell(0, 0, PAGE_WIDTH_MM, PAGE_HEIGHT_MM, PAGE_HEIGHT_MM);
        private final double left = PADDING_MM;
        private final double width = PAGE_WIDTH_MM - 2 * PADDING_MM;
        private double y = PADDING_MM;
        private boolean dry;
        private float scale = 1;

        Drawing(PDPageContentStream out, LabelFonts fonts, PDFont bold, PDFont regular, List<Box> symbols) {
            this.out = out;
            this.fonts = fonts;
            this.bold = bold;
            this.regular = regular;
            this.symbols = symbols;
        }

        void draw(ShippingLabel label) throws IOException {
            double limit = BARCODE_TOP_MM - 1.5;
            dry = true;
            float chosen = 0.4f;
            for (float s = 1; s >= 0.4f; s -= 0.03f) {
                scale = s;
                y = PADDING_MM;
                body(label);
                if (y <= limit) {
                    chosen = s;
                    break;
                }
            }
            dry = false;
            scale = chosen;
            y = PADDING_MM;
            body(label);
            bottom(label);
        }

        /** Everything above the barcode. */
        private void body(ShippingLabel label) throws IOException {
            // Sender: small, across the top.
            block(bold, 6.5f, 5f, FROM + ": " + nullToEmpty(label.senderName()) + " – "
                    + nullToEmpty(label.senderAddress()), width, 3);
            rule();

            // Recipient.
            block(bold, 6.5f, 5f, TO, width, 1);
            block(bold, 11.5f, 8f, label.recipientName(), width, 2);
            block(regular, 9f, 6.5f, label.deliveryAddress(), width, 3);
            block(regular, 9f, 6.5f, label.recipientPhone(), width, 1);
            rule();

            // Delivery: order line, big ward / province on the left, the QR code on the right.
            double rowTop = y;
            double textWidth = width - QR_SIDE_MM - 2;
            if (!dry) {
                LabelDrawing.qr(out, cell, label.labelBarcode(), left + width - QR_SIDE_MM, rowTop, QR_SIDE_MM);
                symbols.add(new Box("qr", left + width - QR_SIDE_MM, rowTop, QR_SIDE_MM, QR_SIDE_MM));
            }
            block(regular, 6.5f, 5f, ORDER + "  " + nullToEmpty(label.orderNumber()), textWidth, 1);
            block(bold, 6.5f, 5f, SHIP_TO, textWidth, 1);
            Destination destination = destination(label.wardName(), label.provinceName(), label.deliveryAddress());
            if (destination.ward() != null) {
                big(destination.ward(), textWidth, 30, 11, 2);
                block(bold, 14f, 8f, destination.province(), textWidth, 1);
            } else {
                big(destination.province(), textWidth, 30, 11, 2);
            }
            y = Math.max(y, rowTop + QR_SIDE_MM) + 1.5;

            // Units per carton, in a box.
            quantityBox(UNITS_PER_CARTON.replace("{0}", NumberFormat.getIntegerInstance(VI).format(label.quantity())));

            if (!label.rotatable()) {
                thisWayUp();
            }

            // The goods.
            y += 1;
            block(bold, 10f, 6.5f, label.sku(), width, 3);
            block(regular, 8.5f, 6f, label.productName(), width, 2);
            String measures = LOT + " " + nullToEmpty(label.lotNumber()) + "  ·  " + size(label) + "  ·  " + GROSS_WEIGHT
                    + " " + kg(label.weightKg());
            if (label.lotNumber() == null || label.lotNumber().isBlank()) {
                measures = size(label) + "  ·  " + GROSS_WEIGHT + " " + kg(label.weightKg());
            }
            block(regular, 8.5f, 6f, measures, width, 2);
            block(bold, 8.5f, 6f, MADE_IN, width, 1);
        }

        /** The barcode, the label code and the LPN: fixed place, fixed size. */
        private void bottom(ShippingLabel label) throws IOException {
            LabelDrawing.barcode(out, cell, label.labelBarcode(), left, BARCODE_TOP_MM, width, BARCODE_HEIGHT_MM);
            symbols.add(new Box("barcode", left, BARCODE_TOP_MM, width, BARCODE_HEIGHT_MM));
            String code = fonts.drawable(label.labelBarcode());
            float size = LabelDrawing.fittingSize(bold, code, width, 14, 7, 0.5f);
            double codeWidth = LabelDrawing.widthMm(bold, code, size);
            double codeTop = BARCODE_TOP_MM + BARCODE_HEIGHT_MM + 0.5;
            LabelDrawing.text(out, cell, bold, size, code, left + (width - codeWidth) / 2,
                    codeTop + LabelDrawing.ascentMm(bold, size));
            String lpn = fonts.drawable(LPN_LINE.formatted(nullToEmpty(label.lpn())));
            float lpnSize = LabelDrawing.fittingSize(regular, lpn, width, 7, 5, 0.25f);
            double lpnWidth = LabelDrawing.widthMm(regular, lpn, lpnSize);
            LabelDrawing.text(out, cell, regular, lpnSize, lpn, left + (width - lpnWidth) / 2,
                    PAGE_HEIGHT_MM - PADDING_MM - 0.6);
        }

        private String size(ShippingLabel label) {
            return plain(label.lengthCm()) + "×" + plain(label.widthCm()) + "×" + plain(label.heightCm()) + " cm";
        }

        private static String kg(BigDecimal value) {
            return value == null ? "-" : NumberFormat.getNumberInstance(VI).format(value.stripTrailingZeros()) + " kg";
        }

        /**
         * A text block at {@code max} points times the scale (not below {@code min}), shrunk to fit {@code maxLines}
         * lines, wrapped on words and, for a word wider than a line, on characters. Only when even {@code min} needs
         * more lines is the rest cut with an ellipsis.
         */
        private void block(PDFont font, float max, float min, String text, double maxWidth, int maxLines)
                throws IOException {
            String drawn = fonts.drawable(nullToEmpty(text)).strip();
            if (drawn.isEmpty()) {
                return;
            }
            float size = Math.max(min, max * scale);
            List<String> rows = rows(font, drawn, maxWidth, size);
            while (rows.size() > maxLines && size > min) {
                size = Math.max(min, size - 0.25f);
                rows = rows(font, drawn, maxWidth, size);
            }
            if (rows.size() > maxLines) {
                String last = String.join(" ", rows.subList(maxLines - 1, rows.size()));
                rows = new ArrayList<>(rows.subList(0, maxLines - 1));
                rows.add(LabelDrawing.cut(font, last, maxWidth, size));
            }
            for (String row : rows) {
                write(font, size, row);
            }
        }

        /** The big ward / province: one line as large as fits from {@code max} down to {@code min}, else wrapped. */
        private void big(String text, double maxWidth, float max, float min, int maxLines) throws IOException {
            String drawn = fonts.drawable(nullToEmpty(text)).strip();
            if (drawn.isEmpty()) {
                return;
            }
            float one = LabelDrawing.fittingSize(bold, drawn, maxWidth, max, min, 0.5f);
            if (LabelDrawing.widthMm(bold, drawn, one) <= maxWidth) {
                write(bold, one, drawn);
            } else {
                block(bold, min + 3, 7f, drawn, maxWidth, maxLines);
            }
        }

        private List<String> rows(PDFont font, String text, double maxWidth, float size) throws IOException {
            List<String> rows = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (String word : text.split("\\s+")) {
                String candidate = current.isEmpty() ? word : current + " " + word;
                if (LabelDrawing.widthMm(font, candidate, size) <= maxWidth) {
                    current.setLength(0);
                    current.append(candidate);
                    continue;
                }
                if (!current.isEmpty()) {
                    rows.add(current.toString());
                    current.setLength(0);
                }
                if (LabelDrawing.widthMm(font, word, size) <= maxWidth) {
                    current.append(word);
                } else {
                    // A word wider than a line (a long SKU): after a hyphen when one fits, else at any character.
                    for (String piece : PickSheet.breakAnywhere(font, word, maxWidth, size)) {
                        if (!current.isEmpty()) {
                            rows.add(current.toString());
                            current.setLength(0);
                        }
                        current.append(piece);
                    }
                }
            }
            if (!current.isEmpty()) {
                rows.add(current.toString());
            }
            return rows;
        }

        private void write(PDFont font, float size, String text) throws IOException {
            if (!dry) {
                LabelDrawing.text(out, cell, font, size, text, left, y + LabelDrawing.ascentMm(font, size));
            }
            y += LabelDrawing.millimetres(size * LINE_SPACING);
        }

        private void rule() throws IOException {
            y += 0.8;
            if (!dry) {
                cell.rect(out, left, y, width, RULE_MM);
                out.fill();
            }
            y += 1.6;
        }

        /** "n CÁI / THÙNG" as large as fits in a frame the width of the label. */
        private void quantityBox(String text) throws IOException {
            String drawn = fonts.drawable(text);
            float size = LabelDrawing.fittingSize(bold, drawn, width - 4, 26, 12, 0.5f);
            double height = 12.5;
            if (!dry) {
                double t = RULE_MM * 2;
                cell.rect(out, left, y, width, t);
                cell.rect(out, left, y + height - t, width, t);
                cell.rect(out, left, y, t, height);
                cell.rect(out, left + width - t, y, t, height);
                out.fill();
                double textWidth = LabelDrawing.widthMm(bold, drawn, size);
                double textHeight = LabelDrawing.ascentMm(bold, size);
                LabelDrawing.text(out, cell, bold, size, drawn, left + (width - textWidth) / 2,
                        y + (height + textHeight * 0.72) / 2);
            }
            y += height + 1.5;
        }

        /** ISO 780 "this way up": two arrows in a square, with its words, in Vietnamese and English. */
        private void thisWayUp() throws IOException {
            double side = 11;
            if (!dry) {
                double t = 0.5;
                cell.rect(out, left, y, side, t);
                cell.rect(out, left, y + side - t, side, t);
                cell.rect(out, left, y, t, side);
                cell.rect(out, left + side - t, y, t, side);
                for (double cx : new double[]{left + side * 0.31, left + side * 0.69}) {
                    cell.rect(out, cx - 0.5, y + side * 0.42, 1.0, side * 0.46);
                    // The head: a triangle, tip up.
                    out.moveTo(LabelDrawing.points(cx), cell.y(y + side * 0.14));
                    out.lineTo(LabelDrawing.points(cx - 1.9), cell.y(y + side * 0.46));
                    out.lineTo(LabelDrawing.points(cx + 1.9), cell.y(y + side * 0.46));
                    out.closePath();
                }
                out.fill();
            }
            double textLeft = left + side + 2.5;
            double textWidth = width - side - 2.5;
            double saved = y;
            y = saved + 1.2;
            // The words share the row with the symbol, to its right.
            shiftedBlock(textLeft, textWidth);
            y = Math.max(saved + side, y) + 1.5;
        }

        private void shiftedBlock(double textLeft, double textWidth) throws IOException {
            String vi = fonts.drawable(THIS_WAY_UP_VI);
            float size = Math.max(7f, LabelDrawing.fittingSize(bold, vi, textWidth, 9.5f, 7f, 0.25f));
            List<String> rows = rows(bold, vi, textWidth, size);
            for (String row : rows) {
                if (!dry) {
                    LabelDrawing.text(out, cell, bold, size, row, textLeft, y + LabelDrawing.ascentMm(bold, size));
                }
                y += LabelDrawing.millimetres(size * LINE_SPACING);
            }
            String en = fonts.drawable(THIS_WAY_UP_EN);
            float enSize = LabelDrawing.fittingSize(regular, en, textWidth, 7f, 5f, 0.25f);
            if (!dry) {
                LabelDrawing.text(out, cell, regular, enSize, LabelDrawing.cut(regular, en, textWidth, enSize), textLeft,
                        y + LabelDrawing.ascentMm(regular, enSize));
            }
            y += LabelDrawing.millimetres(enSize * LINE_SPACING);
        }

        private static String plain(BigDecimal value) {
            return value == null ? "-" : value.stripTrailingZeros().toPlainString();
        }

        private static String nullToEmpty(String text) {
            return text == null ? "" : text;
        }
    }
}
