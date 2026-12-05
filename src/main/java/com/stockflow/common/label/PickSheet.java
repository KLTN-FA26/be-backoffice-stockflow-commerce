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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static com.stockflow.common.label.CompanyPaper.BOTTOM;
import static com.stockflow.common.label.CompanyPaper.INK;
import static com.stockflow.common.label.CompanyPaper.LINE;
import static com.stockflow.common.label.CompanyPaper.M;
import static com.stockflow.common.label.CompanyPaper.MUTED;
import static com.stockflow.common.label.CompanyPaper.NEXT_TOP;
import static com.stockflow.common.label.CompanyPaper.SHADE;
import static com.stockflow.common.label.CompanyPaper.W;
import static com.stockflow.common.label.CompanyPaper.color;
import static com.stockflow.common.label.LabelDrawing.centredBarcode;
import static com.stockflow.common.label.LabelDrawing.cut;
import static com.stockflow.common.label.LabelDrawing.fittingSize;
import static com.stockflow.common.label.LabelDrawing.points;
import static com.stockflow.common.label.LabelDrawing.qr;
import static com.stockflow.common.label.LabelDrawing.squeezedText;
import static com.stockflow.common.label.LabelDrawing.text;
import static com.stockflow.common.label.LabelDrawing.widthMm;
import static com.stockflow.common.label.LabelDrawing.wrap;

/**
 * The pick sheet of a pick task: an A4 paper the picker walks the warehouse with. The cartons are grouped by the bin
 * they stand in - one merged cell per bin, "stop n" in walking order - and every bin and every carton carries its code
 * as a QR code and a Code 128 barcode, both drawn by {@link LabelDrawing} like every label, so the scans the warehouse
 * app asks for (the bin, then the carton's LPN; kltn-docs 07 BR-10) can be made from the paper.
 *
 * <p>Set as the LPN list's sibling ({@link CompanyPaper}): the same letterhead, colours, running head and footer. The
 * symbols keep white room between them - a QR beside its code, the barcode under both, inset from the cell's edges,
 * and never closer than {@link #CLEAR} to any other symbol, in the row or the next - so a phone aimed at one does not
 * catch its neighbour. A bin cut by a page break repeats its cell on the next page,
 * marked continued. Captions come from the message bundles ({@code label.pick-sheet.*}), so no Vietnamese lives in this
 * class. Knows nothing about persistence: the caller reads the task and renders after its transaction has ended.</p>
 */
public final class PickSheet {

    /** The form's code in the box at the top right, and in the footer; the LPN list is SF-KHO-03. */
    public static final String FORM_CODE = "SF-KHO-04";

    /**
     * One carton to take, in walking order.
     *
     * @param bin            the bin it stands in; null when the line has none, and such cartons share one cell
     * @param name           what the SKU is called; null when the catalogue does not answer
     * @param lot            the carton's lot; null when not known
     * @param unitsPerCarton what the carton holds, taken whole
     */
    public record Line(String bin, String lpn, String sku, String name, String lot, int unitsPerCarton) {
        public Line {
            Objects.requireNonNull(lpn, "lpn");
        }
    }

    /**
     * The paper around the lines.
     *
     * @param logo        a PNG, or null for a letterhead without one
     * @param name        the company's name ({@code stockflow.seller.*}); null leaves its line out
     * @param address     the company's address ({@code stockflow.seller.*}); null leaves its line out
     * @param number      the task's number, which the paper is
     * @param destination {@code DISPATCH} or {@code STAGING}
     * @param stagingArea the staging area of a STAGING task; null otherwise
     * @param picker      who picks it; null while the task is not assigned
     * @param lines       the cartons in walking order
     */
    public record Sheet(byte[] logo, String name, String address, String taxCode, String phone, String email, String number,
                        LocalDate day, String printedAt, String orderNumber, String warehouse, String destination,
                        String stagingArea, String picker, String printedBy, List<Line> lines) {
        public Sheet {
            lines = List.copyOf(lines);
        }
    }

    private static final double H = CompanyPaper.H;
    /**
     * A carton's row. 35 mm rather than the 30 it was: a bin of one carton stacks its QR, its barcode and the white room
     * between them in {@link #BIN_BODY}, and what is left is the padding above and below, so that the barcode of one
     * bin and the QR of the next are never closer than a phone camera can tell apart.
     */
    static final double ROW = 35;
    /**
     * The least white room, in millimetres, between any two symbols' drawn boxes (each box already holds its own quiet
     * zone): 10 modules of the widest Code 128 bar we print (0.375 mm) is 3.75 mm and 4 modules of a QR code's largest
     * module (a version-1 symbol on the 22 mm side) is 3.03 mm, so 4 mm clears both, measured at the drawn size. A phone
     * aimed at one symbol then has a clear margin before the next begins.
     */
    static final double CLEAR = 4;
    private static final double HEAD_ROW = 8;
    private static final double TOTAL_ROW = 8;
    private static final double SIGNATURES = 38;
    private static final double FIRST_TABLE_TOP = 89;
    /** #, the bin (QR, code, barcode), the carton's QR, its LPN and barcode, the item, the count, the tick box. */
    private static final double[] COL = {7, 48, 30, 48, 31, 11, 7};
    /** What a bin cell's content needs; it is centred in a taller cell. */
    static final double BIN_BODY = 28;
    private static final double BIN_QR = 15;
    private static final double BIN_BAR_TOP = BIN_QR + 6;
    private static final double BIN_BAR_HEIGHT = 7;
    private static final double CARTON_QR = 22;
    private static final double CARTON_QR_TOP = 6;
    private static final double CARTON_BAR_TOP = 16;
    private static final double CARTON_BAR_HEIGHT = 11;
    private static final Locale VI = Locale.forLanguageTag("vi");

    private PickSheet() {
    }

    /**
     * @return the PDF, the bins in the order their first carton comes in {@code lines}
     * @throws IllegalArgumentException when there is no line; the caller refuses that case first
     */
    public static byte[] render(LabelFonts fonts, Sheet sheet) {
        if (sheet.lines().isEmpty()) {
            throw new IllegalArgumentException("A pick sheet needs at least one carton");
        }
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            new Pen(document, fonts, sheet).draw();
            document.getDocumentInformation().setTitle(caption("title") + " " + sheet.number());
            document.save(bytes);
            return bytes.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not draw the pick sheet " + sheet.number(), ex);
        }
    }

    /**
     * The lines regrouped by bin: every carton of a bin under its first appearance, so a bin the route comes back to (a
     * top-up adds lines after the last stop) is still one stop. Walking order is kept between bins and within one.
     */
    static List<Stop> stops(List<Line> lines) {
        Map<String, List<Line>> byBin = new LinkedHashMap<>();
        for (Line line : lines) {
            byBin.computeIfAbsent(line.bin() == null ? "" : line.bin(), bin -> new ArrayList<>()).add(line);
        }
        List<Stop> stops = new ArrayList<>();
        int number = 1;
        for (Map.Entry<String, List<Line>> entry : byBin.entrySet()) {
            stops.add(new Stop(number++, entry.getKey().isEmpty() ? null : entry.getKey(), entry.getValue()));
        }
        return stops;
    }

    /** One bin to stop at; {@code bin} null for the cartons without one. */
    record Stop(int number, String bin, List<Line> lines) {
    }

    /** A symbol's drawn box in millimetres from the page's top-left, its own quiet zone inside it. */
    record Box(double left, double top, double width, double height) {

        double right() {
            return left + width;
        }

        double bottom() {
            return top + height;
        }

        /** The white room between this box and {@code other}: 0 when they touch or overlap. */
        double clearance(Box other) {
            double across = Math.max(0, Math.max(other.left - right(), left - other.right()));
            double down = Math.max(0, Math.max(other.top - bottom(), top - other.bottom()));
            return Math.hypot(across, down);
        }
    }

    /** The bin's QR, at the left of its content, which starts at {@code contentTop}. */
    private static Box binQrBox(double cellLeft, double contentTop) {
        return new Box(cellLeft + 2.5, contentTop, BIN_QR, BIN_QR);
    }

    /** The bin's barcode as drawn: the box is as wide as the bars and their quiet zones, centred in the cell. */
    private static Box binBarBox(String code, double cellLeft, double contentTop) {
        double width = LabelDrawing.barcodeWidthMm(code, COL[1] - 8);
        return new Box(cellLeft + 4 + (COL[1] - 8 - width) / 2, contentTop + BIN_BAR_TOP, width, BIN_BAR_HEIGHT);
    }

    private static Box cartonQrBox(double cellLeft, double rowTop) {
        return new Box(cellLeft + 4, rowTop + CARTON_QR_TOP, CARTON_QR, CARTON_QR);
    }

    private static Box cartonBarBox(String lpn, double cellLeft, double rowTop) {
        double room = COL[3] - 6;
        double width = LabelDrawing.barcodeWidthMm(lpn, room);
        return new Box(cellLeft + 3 + (room - width) / 2, rowTop + CARTON_BAR_TOP, width, CARTON_BAR_HEIGHT);
    }

    /**
     * Every symbol of one row as drawn, for a test to measure the white room between them: the bin's QR and barcode
     * (none when {@code bin} is null) in a bin cell from {@code binCellTop}, {@code binCellHeight} tall, and the
     * carton's QR and barcode in the row at {@code rowTop}. The drawing uses the same boxes.
     */
    static List<Box> symbols(String bin, String lpn, double rowTop, double binCellTop, double binCellHeight) {
        List<Box> boxes = new ArrayList<>();
        double cellLeft = M + COL[0];
        if (bin != null) {
            double contentTop = binCellTop + (binCellHeight - BIN_BODY) / 2;
            boxes.add(binQrBox(cellLeft, contentTop));
            boxes.add(binBarBox(bin, cellLeft, contentTop));
        }
        double cartonLeft = cellLeft + COL[1];
        boxes.add(cartonQrBox(cartonLeft, rowTop));
        boxes.add(cartonBarBox(lpn, cartonLeft + COL[2], rowTop));
        return boxes;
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
        private final List<Stop> stops;

        Pen(PDDocument document, LabelFonts fonts, Sheet sheet) throws IOException {
            this.document = document;
            this.fonts = fonts;
            this.sheet = sheet;
            this.regular = PDType0Font.load(document, new ByteArrayInputStream(fonts.regular()));
            this.bold = PDType0Font.load(document, new ByteArrayInputStream(fonts.bold()));
            this.logo = sheet.logo() == null ? null : PDImageXObject.createFromByteArray(document, sheet.logo(), "logo");
            this.stops = stops(sheet.lines());
        }

        void draw() throws IOException {
            int number = 0;
            double top = 0;
            boolean totalled = false;
            int stop = 0;
            int within = 0;
            while (stop < stops.size()) {
                boolean first = pages.isEmpty();
                try (PDPageContentStream out = newPage()) {
                    if (first) {
                        letterhead(out);
                    } else {
                        CompanyPaper.runningHead(out, page, regular, bold, caption("title"), sheet.number());
                    }
                    top = tableHead(out, first ? FIRST_TABLE_TOP : NEXT_TOP);
                    // Whole rows until the page is full; a bin cut here carries on, its cell repeated, on the next.
                    while (stop < stops.size() && top + ROW <= BOTTOM) {
                        Stop current = stops.get(stop);
                        int rows = Math.min(current.lines().size() - within, (int) ((BOTTOM - top) / ROW));
                        binCell(out, current, top, rows * ROW, within > 0);
                        for (int k = 0; k < rows; k++) {
                            row(out, current.lines().get(within + k), ++number, top);
                            top += ROW;
                            if (k < rows - 1) {
                                cartonRule(out, top);
                            }
                        }
                        within += rows;
                        if (within == current.lines().size()) {
                            stop++;
                            within = 0;
                        }
                        // A firm line under a bin, and under the part of one a page break cut.
                        color(out, INK);
                        page.rect(out, M, top - 0.35, W - 2 * M, 0.35);
                        out.fill();
                    }
                    if (stop == stops.size() && top + TOTAL_ROW <= BOTTOM) {
                        top = total(out, top);
                        totalled = true;
                    }
                }
            }
            // The signatures stay together, under the total: on the last page when both fit, else on a page of their own.
            PDPage last = pages.get(pages.size() - 1);
            if (!totalled || top + SIGNATURES > BOTTOM) {
                try (PDPageContentStream out = newPage()) {
                    CompanyPaper.runningHead(out, page, regular, bold, caption("title"), sheet.number());
                    top = totalled ? NEXT_TOP : total(out, NEXT_TOP);
                }
                last = pages.get(pages.size() - 1);
            }
            try (PDPageContentStream out = append(last)) {
                signatures(out, top + 6);
            }
            // Page numbers last: the count is known only now.
            String footer = caption("footer", FORM_CODE, sheet.number(), sheet.orderNumber());
            for (int p = 0; p < pages.size(); p++) {
                try (PDPageContentStream out = append(pages.get(p))) {
                    CompanyPaper.footer(out, page, regular, fonts.drawable(footer), p + 1, pages.size());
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
            CompanyPaper.letterhead(out, page, fonts, regular, bold, logo, sheet.name(),
                    CompanyPaper.companyLines(sheet.address(), sheet.taxCode(), sheet.phone(), sheet.email()),
                    new String[][]{{CompanyPaper.caption("form"), FORM_CODE},
                            {CompanyPaper.caption("number"), sheet.number()},
                            {CompanyPaper.caption("printed-at"), sheet.printedAt()}});

            color(out, INK);
            centred(out, bold, 16, caption("title"), M + 33);
            color(out, MUTED);
            centred(out, regular, 8.5f, caption("subtitle"), M + 38);
            color(out, INK);
            centred(out, regular, 9, dated(), M + 43.5);

            double half = (W - 2 * M) / 2;
            String[][] fields = {
                    {caption("order"), sheet.orderNumber(), caption("warehouse"), sheet.warehouse()},
                    {caption("destination"), destination(), caption("picker"),
                            sheet.picker() == null ? caption("unassigned") : sheet.picker()},
                    {caption("total"), totalText(), caption("printed-by"), sheet.printedBy()}};
            double line = M + 52;
            for (String[] field : fields) {
                field(out, field[0], field[1], M, line, half - 22);
                field(out, field[2], field[3], M + half, line, half - 22);
                line += 5.4;
            }
            color(out, MUTED);
            text(out, page, regular, 7.2f, cut(regular, caption("hint"), W - 2 * M, 7.2f), M, line + 1.1);
        }

        private double tableHead(PDPageContentStream out, double top) throws IOException {
            color(out, INK);
            page.rect(out, M, top, W - 2 * M, HEAD_ROW);
            out.fill();
            color(out, Color.WHITE);
            String[] heads = {"#", caption("col.bin"), caption("col.qr"), caption("col.lpn"), caption("col.item"),
                    caption("col.count")};
            double x = M;
            for (int k = 0; k < heads.length; k++) {
                String head = fonts.drawable(heads[k]);
                if (widthMm(bold, head, 6.8f) > COL[k] - 2 && head.indexOf('/') > 0) {
                    // Two lines, broken after the slash: "Số cái/" over "thùng".
                    int slash = head.indexOf('/') + 1;
                    text(out, page, bold, 6.2f, head.substring(0, slash), x + 2, top + 3.6);
                    text(out, page, bold, 6.2f, cut(bold, head.substring(slash), COL[k] - 2, 6.2f), x + 2, top + 6.6);
                } else {
                    text(out, page, bold, 6.8f, cut(bold, head, COL[k] - 2, 6.8f), x + 2, top + 5.3);
                }
                x += COL[k];
            }
            out.setStrokingColor(Color.WHITE);
            out.setLineWidth(points(0.25));
            page.rect(out, W - M - COL[6] + 1.7, top + 2.2, 3.6, 3.6);
            out.stroke();
            return top + HEAD_ROW;
        }

        /**
         * The bin's merged cell: the QR at the left beside "stop n", the code and its count of cartons, and the barcode
         * across the cell under them, inset from both edges.
         */
        private void binCell(PDPageContentStream out, Stop stop, double top, double height, boolean continued)
                throws IOException {
            double left = M + COL[0];
            double width = COL[1];
            color(out, SHADE);
            page.rect(out, left, top, width, height);
            out.fill();
            double t = top + (height - BIN_BODY) / 2;
            String cartons = caption("cartons", stop.lines().size())
                    + (continued ? "  " + caption("continued-bin") : "");
            if (stop.bin() == null) {
                color(out, MUTED);
                text(out, page, bold, 6.6f, caption("stop", stop.number()), left + 2.5, t + 5);
                color(out, INK);
                text(out, page, bold, 9, cut(bold, caption("no-bin"), width - 5, 9), left + 2.5, t + 10.3);
                color(out, MUTED);
                text(out, page, regular, 6.8f, cartons, left + 2.5, t + 14.3);
                return;
            }
            String code = stop.bin();
            color(out, Color.BLACK);
            Box binQr = binQrBox(left, t);
            qr(out, page, code, binQr.left(), binQr.top(), BIN_QR);
            double textLeft = left + 20;
            double textWidth = width - 22;
            color(out, MUTED);
            text(out, page, bold, 6.6f, caption("stop", stop.number()), textLeft, t + 4);
            color(out, INK);
            String drawn = fonts.drawable(code);
            squeezedText(out, page, bold, fittingSize(bold, drawn, textWidth, 11, 7, 0.25f), drawn, textLeft, t + 9.3,
                    textWidth);
            color(out, MUTED);
            text(out, page, regular, 6.8f, cut(regular, cartons, textWidth, 6.8f), textLeft, t + 13.3);
            color(out, Color.BLACK);
            centredBarcode(out, page, code, left + 4, t + BIN_BAR_TOP, width - 8, BIN_BAR_HEIGHT);
        }

        private void row(PDPageContentStream out, Line line, int number, double top) throws IOException {
            double x = M;
            color(out, MUTED);
            text(out, page, bold, 9, String.valueOf(number), x + 2, top + 6);
            x += COL[0] + COL[1];

            color(out, Color.BLACK);
            Box cartonQr = cartonQrBox(x, top);
            qr(out, page, line.lpn(), cartonQr.left(), cartonQr.top(), CARTON_QR);
            x += COL[2];

            color(out, INK);
            double lpnWidth = COL[3] - 6;
            squeezedText(out, page, bold, fittingSize(bold, line.lpn(), lpnWidth, 11.5f, 8, 0.25f), line.lpn(),
                    x + 3, top + 11, lpnWidth);
            color(out, Color.BLACK);
            centredBarcode(out, page, line.lpn(), x + 3, top + CARTON_BAR_TOP, lpnWidth, CARTON_BAR_HEIGHT);
            x += COL[3];

            double itemWidth = COL[4] - 3;
            color(out, INK);
            // The full SKU, never cut: wrapped after a hyphen or anywhere, the type shrinking for a very long one.
            String sku = fonts.drawable(line.sku());
            float skuSize = 8.2f;
            List<String> skuRows = breakAnywhere(bold, sku, itemWidth, skuSize);
            while (skuRows.size() > 4 && skuSize > 5.5f) {
                skuSize -= 0.3f;
                skuRows = breakAnywhere(bold, sku, itemWidth, skuSize);
            }
            double cursor = top + 6;
            for (String part : skuRows) {
                text(out, page, bold, skuSize, part, x + 2, cursor);
                cursor += skuSize * 0.45;
            }
            cursor += 0.4;
            if (line.name() != null) {
                color(out, MUTED);
                for (String part : wrap(regular, fonts.drawable(line.name()), itemWidth, 7, 2)) {
                    text(out, page, regular, 7, part, x + 2, cursor);
                    cursor += 3.3;
                }
            }
            if (line.lot() != null) {
                color(out, INK);
                String lot = fonts.drawable(line.lot());
                float size = fittingSize(bold, lot, itemWidth, 7.6f, 6.4f, 0.2f);
                text(out, page, bold, size, cut(bold, lot, itemWidth, size), x + 2, Math.max(top + 22, cursor + 1));
            }
            x += COL[4];

            color(out, INK);
            String count = units(line.unitsPerCarton());
            float size = fittingSize(bold, count, COL[5] - 1.5, 10, 6.5f, 0.25f);
            text(out, page, bold, size, count, x + COL[5] - 1.5 - widthMm(bold, count, size), top + 6.3);
            x += COL[5];

            out.setStrokingColor(INK);
            out.setLineWidth(points(0.3));
            page.rect(out, x + 1.4, top + 2.2, 4.2, 4.2);
            out.stroke();
        }

        /** A hair line between two cartons of one bin: never through the bin's merged cell. */
        private void cartonRule(PDPageContentStream out, double top) throws IOException {
            color(out, LINE);
            page.rect(out, M, top - 0.15, COL[0], 0.15);
            page.rect(out, M + COL[0] + COL[1], top - 0.15, W - 2 * M - COL[0] - COL[1], 0.15);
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
            String[] signers = {caption("signer.preparer"), caption("signer.picker"), caption("signer.keeper")};
            String[] names = {sheet.printedBy(), sheet.picker(), null};
            double width = (W - 2 * M) / 3;
            color(out, INK);
            String date = dated();
            text(out, page, regular, 8.4f, date, W - M - width / 2 - widthMm(regular, date, 8.4f) / 2, top);
            String hint = CompanyPaper.caption("sign-hint");
            for (int k = 0; k < signers.length; k++) {
                double middle = M + width * k + width / 2;
                color(out, INK);
                text(out, page, bold, 8.6f, signers[k], middle - widthMm(bold, signers[k], 8.6f) / 2, top + 6);
                color(out, MUTED);
                text(out, page, regular, 7.4f, hint, middle - widthMm(regular, hint, 7.4f) / 2, top + 10);
                if (names[k] != null) {
                    color(out, INK);
                    String name = cut(bold, fonts.drawable(names[k]), width - 4, 8.4f);
                    text(out, page, bold, 8.4f, name, middle - widthMm(bold, name, 8.4f) / 2, top + 30);
                }
            }
        }

        private void field(PDPageContentStream out, String label, String value, double x, double y,
                           double valueWidth) throws IOException {
            color(out, MUTED);
            text(out, page, regular, 8.4f, label, x, y);
            color(out, INK);
            String drawn = fonts.drawable(value == null ? "-" : value);
            float size = fittingSize(bold, drawn, valueWidth, 8.4f, 6.5f, 0.2f);
            text(out, page, bold, size, cut(bold, drawn, valueWidth, size), x + 20, y);
        }

        private void centred(PDPageContentStream out, PDFont font, float size, String value, double baseline)
                throws IOException {
            text(out, page, font, size, value, (W - widthMm(font, value, size)) / 2, baseline);
        }

        private String destination() {
            return "STAGING".equals(sheet.destination())
                    ? caption("destination.staging", sheet.stagingArea() == null ? "-" : sheet.stagingArea())
                    : caption("destination.dispatch");
        }

        private String dated() {
            LocalDate day = sheet.day();
            return CompanyPaper.caption("date", "%02d".formatted(day.getDayOfMonth()),
                    "%02d".formatted(day.getMonthValue()), String.valueOf(day.getYear()));
        }

        private String totalText() {
            long units = sheet.lines().stream().mapToLong(Line::unitsPerCarton).sum();
            return caption("total-value", sheet.lines().size(), stops.size(), units(units));
        }
    }

    /** Word-less text broken into rows of {@code widthMm}: after a hyphen when one fits, else at any character. */
    static List<String> breakAnywhere(org.apache.pdfbox.pdmodel.font.PDFont font, String text, double widthMm,
                                      float size) throws IOException {
        List<String> rows = new ArrayList<>();
        StringBuilder row = new StringBuilder();
        int lastHyphen = -1;
        for (int i = 0; i < text.length(); i++) {
            row.append(text.charAt(i));
            if (text.charAt(i) == '-') {
                lastHyphen = row.length();
            }
            if (widthMm(font, row.toString(), size) > widthMm && row.length() > 1) {
                int at = lastHyphen > 0 ? lastHyphen : row.length() - 1;
                rows.add(row.substring(0, at));
                row.delete(0, at);
                lastHyphen = -1;
            }
        }
        if (!row.isEmpty()) {
            rows.add(row.toString());
        }
        return rows;
    }

    /** A count the Vietnamese way, "10.700". */
    private static String units(long units) {
        return String.format(VI, "%,d", units);
    }

    /** The Vietnamese caption {@code label.pick-sheet.<key>}, its {@code {n}} filled in. */
    static String caption(String key, Object... arguments) {
        return CompanyPaper.format("label.pick-sheet." + key, arguments);
    }
}
