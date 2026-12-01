package com.stockflow.common.label;

import com.stockflow.common.label.LabelDrawing.Cell;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.text.MessageFormat;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.stockflow.common.label.LabelDrawing.barcode;
import static com.stockflow.common.label.LabelDrawing.cut;
import static com.stockflow.common.label.LabelDrawing.fittingSize;
import static com.stockflow.common.label.LabelDrawing.points;
import static com.stockflow.common.label.LabelDrawing.qr;
import static com.stockflow.common.label.LabelDrawing.squeezedText;
import static com.stockflow.common.label.LabelDrawing.text;
import static com.stockflow.common.label.LabelDrawing.widthMm;
import static com.stockflow.common.label.LabelDrawing.wrap;

/**
 * The LPN list: an A4 paper of cartons, one row each with its LPN as a QR code and a Code 128 barcode, for scanning
 * where the cartons' own labels cannot be reached - a demonstration away from a real warehouse, or a pallet whose
 * labels face the wall. Both symbols carry exactly the LPN, drawn by {@link LabelDrawing} like every label, so a scanner
 * that reads a carton label reads this list.
 *
 * <p>Set as a company paper: the StockFlowCommerce letterhead (logo, the company's lines of {@code stockflow.seller.*}),
 * a box with the form's number, a centred title dated the Vietnamese way, then the table, which carries on over pages
 * under a short running head, a total, and the three signatures kept together on the last page or one of their own.
 * Captions come from the message bundles ({@code label.lpn-list.*}), so no Vietnamese lives in this class. Knows
 * nothing about persistence: the caller chooses the cartons and renders after its transaction has ended.</p>
 */
public final class LpnListSheet {

    /** The form's code in the box at the top right, and in the footer. */
    public static final String FORM_CODE = "SF-KHO-03";

    /**
     * One carton.
     *
     * @param name    what the SKU is called; null when the catalogue does not answer
     * @param lot     the carton's lot; null when not known
     * @param counted false while the carton is still to be counted on its receipt
     */
    public record Line(String lpn, String sku, String name, String lot, boolean counted, int nominalQty, String unit) {
        public Line {
            Objects.requireNonNull(lpn, "lpn");
        }
    }

    /**
     * The paper around the lines.
     *
     * @param logo         a PNG, or null for a letterhead without one
     * @param address      the company's address ({@code stockflow.seller.*}); null leaves its line out
     * @param taxCode      the company's tax code; it, the phone and the e-mail share a line, each left out when null
     * @param number       the paper's number, unique enough to tell two prints apart
     * @param day          the day it is dated
     * @param printedAt    the moment it was printed, as the reader reads it
     * @param location     the location whose cartons these are; null when the cartons were picked by hand
     * @param printedBy    who printed it; it heads the preparer's signature
     */
    public record Sheet(byte[] logo, String address, String taxCode, String phone, String email, String number,
                        LocalDate day, String printedAt, String location, String printedBy, List<Line> lines) {
        public Sheet {
            lines = List.copyOf(lines);
        }

        /** The company's lines under the wordmark: its address, then its tax code and contacts; none when all blank. */
        List<String> companyLines() {
            List<String> contacts = new ArrayList<>();
            if (taxCode != null) {
                contacts.add(caption("tax-code", taxCode));
            }
            if (phone != null) {
                contacts.add(caption("phone", phone));
            }
            if (email != null) {
                contacts.add(caption("email", email));
            }
            List<String> lines = new ArrayList<>();
            if (address != null) {
                lines.add(caption("address", address));
            }
            if (!contacts.isEmpty()) {
                lines.add(String.join("     ", contacts));
            }
            return lines;
        }
    }

    private static final double W = 210;
    private static final double H = 297;
    private static final double M = 14;
    private static final double ROW = 25;
    private static final double HEAD_ROW = 8;
    private static final double TOTAL_ROW = 8;
    private static final double SIGNATURES = 38;
    private static final double FIRST_TABLE_TOP = 88;
    private static final double NEXT_TABLE_TOP = 34;
    private static final double BOTTOM = H - 20;
    /** #, QR, LPN and barcode, item, lot, count, the tick box; they add up to the text width. */
    private static final double[] COL = {8, 25, 56, 45, 27, 15.5, 5.5};
    private static final double QR_MM = 23;
    private static final double LOGO_MM = 20;

    private static final Color INK = new Color(0x1A, 0x1A, 0x1A);
    private static final Color MUTED = new Color(0x5F, 0x63, 0x68);
    private static final Color LINE = new Color(0xC8, 0xCC, 0xD0);
    private static final Color SHADE = new Color(0xF3, 0xF4, 0xF6);
    /** The navy and the teal of the logo's "StockFlow", as the front end sets the wordmark. */
    private static final Color NAVY = new Color(0x03, 0x20, 0x4C);
    private static final Color TEAL = new Color(0x02, 0xA5, 0x98);

    private static final int FIRST_PAGE_ROWS = (int) ((BOTTOM - FIRST_TABLE_TOP - HEAD_ROW) / ROW);
    private static final int NEXT_PAGE_ROWS = (int) ((BOTTOM - NEXT_TABLE_TOP - HEAD_ROW) / ROW);

    private LpnListSheet() {
    }

    /**
     * @return the PDF, the lines in the order given
     * @throws IllegalArgumentException when there is no line; the caller refuses that case first
     */
    public static byte[] render(LabelFonts fonts, Sheet sheet) {
        if (sheet.lines().isEmpty()) {
            throw new IllegalArgumentException("An LPN list needs at least one carton");
        }
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            new Pen(document, fonts, sheet).draw();
            document.getDocumentInformation().setTitle(caption("title") + " " + sheet.number());
            document.save(bytes);
            return bytes.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not draw the LPN list " + sheet.number(), ex);
        }
    }

    private static final class Pen {

        private final PDDocument document;
        private final LabelFonts fonts;
        private final Sheet sheet;
        private final PDFont regular;
        private final PDFont bold;
        private final PDImageXObject logo;
        private final Cell page = new Cell(0, 0, W, H, H);
        private final List<PDPage> pages = new ArrayList<>();

        Pen(PDDocument document, LabelFonts fonts, Sheet sheet) throws IOException {
            this.document = document;
            this.fonts = fonts;
            this.sheet = sheet;
            this.regular = PDType0Font.load(document, new ByteArrayInputStream(fonts.regular()));
            this.bold = PDType0Font.load(document, new ByteArrayInputStream(fonts.bold()));
            this.logo = sheet.logo() == null ? null : PDImageXObject.createFromByteArray(document, sheet.logo(), "logo");
        }

        void draw() throws IOException {
            List<Line> lines = sheet.lines();
            int next = 0;
            double top = 0;
            boolean totalled = false;
            while (next < lines.size()) {
                boolean first = pages.isEmpty();
                try (PDPageContentStream out = newPage()) {
                    if (first) {
                        letterhead(out);
                    } else {
                        runningHead(out);
                    }
                    top = tableHead(out, first ? FIRST_TABLE_TOP : NEXT_TABLE_TOP);
                    int room = first ? FIRST_PAGE_ROWS : NEXT_PAGE_ROWS;
                    for (int k = 0; k < room && next < lines.size(); k++, next++) {
                        row(out, lines.get(next), next + 1, top);
                        top += ROW;
                    }
                    if (next == lines.size() && top + TOTAL_ROW <= BOTTOM) {
                        top = total(out, top);
                        totalled = true;
                    }
                }
            }
            // The signatures stay together, under the total: on the last page when both fit, else on a page of their own.
            PDPage last = pages.get(pages.size() - 1);
            if (!totalled || top + SIGNATURES > BOTTOM) {
                try (PDPageContentStream out = newPage()) {
                    runningHead(out);
                    top = totalled ? NEXT_TABLE_TOP : total(out, NEXT_TABLE_TOP);
                }
                last = pages.get(pages.size() - 1);
            }
            try (PDPageContentStream out = append(last)) {
                signatures(out, top + 6);
            }
            // Page numbers last: the count is known only now.
            for (int p = 0; p < pages.size(); p++) {
                try (PDPageContentStream out = append(pages.get(p))) {
                    footer(out, p + 1, pages.size());
                }
            }
        }

        private PDPageContentStream newPage() throws IOException {
            PDPage next = new PDPage(PDRectangle.A4);
            document.addPage(next);
            pages.add(next);
            return new PDPageContentStream(document, next);
        }

        private PDPageContentStream append(PDPage onto) throws IOException {
            return new PDPageContentStream(document, onto, PDPageContentStream.AppendMode.APPEND, true);
        }

        private void letterhead(PDPageContentStream out) throws IOException {
            double textLeft = M;
            if (logo != null) {
                // The logo keeps its proportions inside a square.
                float side = points(LOGO_MM);
                float scale = Math.min(side / logo.getWidth(), side / logo.getHeight());
                float width = logo.getWidth() * scale;
                float height = logo.getHeight() * scale;
                out.drawImage(logo, points(M - 1), page.y(M - 2.5) - height, width, height);
                textLeft = M + LOGO_MM + 2.5;
            }
            double boxWidth = 50;
            double boxLeft = W - M - boxWidth;
            double textWidth = boxLeft - 4 - textLeft;

            double x = textLeft;
            String[] wordmark = {"Stock", "Flow", "Commerce"};
            for (int k = 0; k < wordmark.length; k++) {
                color(out, k == 1 ? TEAL : NAVY);
                text(out, page, bold, 15, wordmark[k], x, M + 6);
                x += widthMm(bold, wordmark[k], 15);
            }
            color(out, MUTED);
            text(out, page, bold, 6.6f, cut(bold, caption("tagline"), textWidth, 6.6f), textLeft, M + 10.3);
            color(out, INK);
            double y = M + 14.3;
            for (String line : sheet.companyLines()) {
                text(out, page, regular, 7.4f, cut(regular, fonts.drawable(line), textWidth, 7.4f), textLeft, y);
                y += 3.4;
            }

            out.setStrokingColor(INK);
            out.setLineWidth(points(0.25));
            page.rect(out, boxLeft, M - 1, boxWidth, 18);
            out.stroke();
            String[][] box = {{caption("form"), FORM_CODE}, {caption("number"), sheet.number()},
                    {caption("printed-at"), sheet.printedAt()}};
            double boxLine = M + 3.6;
            for (String[] entry : box) {
                color(out, MUTED);
                text(out, page, regular, 7.6f, entry[0], boxLeft + 2.5, boxLine);
                color(out, INK);
                text(out, page, bold, 7.8f, cut(bold, entry[1], boxWidth - 18.5, 7.8f), boxLeft + 16, boxLine);
                boxLine += 5.2;
            }

            color(out, NAVY);
            page.rect(out, M, M + 21, W - 2 * M, 0.7);
            page.rect(out, M, M + 22.2, W - 2 * M, 0.2);
            out.fill();

            color(out, INK);
            centred(out, bold, 16, caption("title"), M + 33);
            color(out, MUTED);
            centred(out, regular, 8.5f, caption("subtitle"), M + 38);
            color(out, INK);
            centred(out, regular, 9, dated(), M + 43.5);

            double half = (W - 2 * M) / 2;
            double line = M + 52;
            String chosen = sheet.location() == null ? caption("chosen-lpns")
                    : caption("chosen-location", sheet.location());
            field(out, caption("chosen-by"), chosen, M, line, 18, half - 22);
            field(out, caption("printed-by"), fonts.drawable(sheet.printedBy()), M + half, line, 20, half - 20);
            line += 5.4;
            field(out, caption("total"), totalText(), M, line, 18, half - 22);
            color(out, MUTED);
            text(out, page, regular, 7.2f, cut(regular, caption("hint"), W - 2 * M, 7.2f), M, line + 6.5);
        }

        private void runningHead(PDPageContentStream out) throws IOException {
            color(out, INK);
            text(out, page, bold, 9.5f, caption("title"), M, M + 4);
            color(out, MUTED);
            String number = caption("number") + " " + sheet.number();
            text(out, page, regular, 8, number, W - M - widthMm(regular, number, 8), M + 4);
            String continued = caption("continued");
            text(out, page, regular, 7.5f, continued, W - M - widthMm(regular, continued, 7.5f), M + 8.5);
            color(out, NAVY);
            page.rect(out, M, M + 11.5, W - 2 * M, 0.5);
            out.fill();
        }

        private double tableHead(PDPageContentStream out, double top) throws IOException {
            color(out, INK);
            page.rect(out, M, top, W - 2 * M, HEAD_ROW);
            out.fill();
            color(out, Color.WHITE);
            String[] heads = {"#", caption("col.qr"), caption("col.lpn"), caption("col.item"), caption("col.lot"),
                    caption("col.count")};
            double x = M;
            for (int k = 0; k < heads.length; k++) {
                text(out, page, bold, 6.8f, heads[k], x + 2, top + 5.3);
                x += COL[k];
            }
            out.setStrokingColor(Color.WHITE);
            out.setLineWidth(points(0.25));
            page.rect(out, W - M - COL[6] + 0.9, top + 2.2, 3.6, 3.6);
            out.stroke();
            return top + HEAD_ROW;
        }

        private void row(PDPageContentStream out, Line line, int number, double top) throws IOException {
            double x = M;
            color(out, MUTED);
            text(out, page, bold, 9, String.valueOf(number), x + 2.2, top + 6);
            x += COL[0];
            color(out, Color.BLACK);
            qr(out, page, line.lpn(), x + 1, top + 1, QR_MM);
            x += COL[1];

            color(out, INK);
            double lpnWidth = COL[2] - 4;
            squeezedText(out, page, bold, fittingSize(bold, line.lpn(), lpnWidth, 12.5f, 9, 0.5f), line.lpn(),
                    x + 2, top + 7, lpnWidth);
            color(out, Color.BLACK);
            // The quiet zones may run into the column's padding: they are white anyway, and a wider symbol scans better.
            barcode(out, page, line.lpn(), x - 1.5, top + 10, COL[2] + 1, 10);
            x += COL[2];

            double itemWidth = COL[3] - 4;
            color(out, INK);
            text(out, page, bold, 8.2f, cut(bold, fonts.drawable(line.sku()), itemWidth, 8.2f), x + 2, top + 6);
            color(out, MUTED);
            double nameLine = top + 10.2;
            if (line.name() != null) {
                for (String part : wrap(regular, fonts.drawable(line.name()), itemWidth, 7.3f, 2)) {
                    text(out, page, regular, 7.3f, part, x + 2, nameLine);
                    nameLine += 3.4;
                }
            }
            if (!line.counted()) {
                color(out, INK);
                text(out, page, bold, 6.6f, LabelCaptions.vietnamese("label.carton.not-counted"), x + 2, top + 20.5);
            }
            x += COL[3];

            color(out, INK);
            if (line.lot() != null) {
                String lot = fonts.drawable(line.lot());
                float size = fittingSize(bold, lot, COL[4] - 3, 8.2f, 6.8f, 0.2f);
                text(out, page, bold, size, cut(bold, lot, COL[4] - 3, size), x + 2, top + 6);
            }
            x += COL[4];

            String count = String.valueOf(line.nominalQty());
            text(out, page, bold, 10, count, x + COL[5] - 2 - widthMm(bold, count, 10), top + 6.3);
            if (line.unit() != null) {
                color(out, MUTED);
                String unit = cut(regular, fonts.drawable(line.unit()), COL[5] - 2, 6.4f);
                text(out, page, regular, 6.4f, unit, x + COL[5] - 2 - widthMm(regular, unit, 6.4f), top + 9.6);
            }
            x += COL[5];

            out.setStrokingColor(INK);
            out.setLineWidth(points(0.3));
            page.rect(out, x + 0.6, top + 2.2, 4.2, 4.2);
            out.stroke();
            color(out, LINE);
            page.rect(out, M, top + ROW - 0.15, W - 2 * M, 0.15);
            out.fill();
        }

        private double total(PDPageContentStream out, double top) throws IOException {
            color(out, SHADE);
            page.rect(out, M, top, W - 2 * M, TOTAL_ROW);
            out.fill();
            color(out, INK);
            text(out, page, bold, 8.5f, caption("grand-total"), M + 2, top + 5.4);
            String value = totalText();
            text(out, page, bold, 8.5f, value, W - M - 2 - widthMm(bold, value, 8.5f), top + 5.4);
            return top + TOTAL_ROW;
        }

        private void signatures(PDPageContentStream out, double top) throws IOException {
            String[] signers = {caption("signer.preparer"), caption("signer.keeper"), caption("signer.checker")};
            double width = (W - 2 * M) / 3;
            color(out, INK);
            String date = dated();
            text(out, page, regular, 8.4f, date, W - M - width / 2 - widthMm(regular, date, 8.4f) / 2, top);
            String hint = caption("sign-hint");
            for (int k = 0; k < signers.length; k++) {
                double middle = M + width * k + width / 2;
                color(out, INK);
                text(out, page, bold, 8.6f, signers[k], middle - widthMm(bold, signers[k], 8.6f) / 2, top + 6);
                color(out, MUTED);
                text(out, page, regular, 7.4f, hint, middle - widthMm(regular, hint, 7.4f) / 2, top + 10);
            }
            color(out, INK);
            String name = cut(bold, fonts.drawable(sheet.printedBy()), width - 4, 8.4f);
            text(out, page, bold, 8.4f, name, M + width / 2 - widthMm(bold, name, 8.4f) / 2, top + 30);
        }

        private void footer(PDPageContentStream out, int number, int of) throws IOException {
            color(out, LINE);
            page.rect(out, M, H - 14, W - 2 * M, 0.2);
            out.fill();
            color(out, MUTED);
            String pageText = caption("page", number, of);
            double pageWidth = widthMm(regular, pageText, 7);
            text(out, page, regular, 7, cut(regular, caption("footer", FORM_CODE), W - 2 * M - pageWidth - 4, 7),
                    M, H - 9.5);
            text(out, page, regular, 7, pageText, W - M - pageWidth, H - 9.5);
        }

        private void field(PDPageContentStream out, String label, String value, double x, double y, double labelWidth,
                           double valueWidth) throws IOException {
            color(out, MUTED);
            text(out, page, regular, 8.4f, label, x, y);
            color(out, INK);
            text(out, page, bold, 8.4f, cut(bold, value, valueWidth, 8.4f), x + labelWidth, y);
        }

        private void centred(PDPageContentStream out, PDFont font, float size, String value, double baseline)
                throws IOException {
            text(out, page, font, size, value, (W - widthMm(font, value, size)) / 2, baseline);
        }

        private String dated() {
            LocalDate day = sheet.day();
            return caption("date", "%02d".formatted(day.getDayOfMonth()), "%02d".formatted(day.getMonthValue()),
                    String.valueOf(day.getYear()));
        }

        private String totalText() {
            long skus = sheet.lines().stream().map(Line::sku).distinct().count();
            return caption("total-value", sheet.lines().size(), skus);
        }

        private static void color(PDPageContentStream out, Color color) throws IOException {
            out.setNonStrokingColor(color);
        }
    }

    /** The Vietnamese caption {@code label.lpn-list.<key>}, its {@code {n}} filled in. */
    static String caption(String key, Object... arguments) {
        String pattern = LabelCaptions.vietnamese("label.lpn-list." + key);
        return arguments.length == 0 ? pattern : new MessageFormat(pattern).format(stringsOf(arguments));
    }

    /** Numbers as plain text: MessageFormat would group 1000 as "1,000" in the default locale. */
    private static Object[] stringsOf(Object[] arguments) {
        Object[] strings = new Object[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            strings[i] = String.valueOf(arguments[i]);
        }
        return strings;
    }
}
