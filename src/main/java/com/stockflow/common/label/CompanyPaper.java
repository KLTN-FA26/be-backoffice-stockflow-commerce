package com.stockflow.common.label;

import com.stockflow.common.label.LabelDrawing.Cell;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.awt.Color;
import java.io.IOException;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;

import static com.stockflow.common.label.LabelDrawing.cut;
import static com.stockflow.common.label.LabelDrawing.points;
import static com.stockflow.common.label.LabelDrawing.text;
import static com.stockflow.common.label.LabelDrawing.widthMm;

/**
 * What the A4 warehouse papers drawn on the label stack share, so they read as one family: the colours and the company
 * letterhead - the logo and name of {@code stockflow.seller.*} (the same a quotation is headed by), its lines, a box of the
 * form's code, number and print time, and the navy double rule under it. The LPN list ({@link LpnListSheet}) and the
 * pick sheet ({@link PickSheet}) draw it; each draws its own title and table under it.
 *
 * <p>Its captions are the LPN list's ({@code label.lpn-list.*}): it was drawn first, and the words are the company's,
 * not the list's.</p>
 */
final class CompanyPaper {

    static final double W = 210;
    static final double H = 297;
    /** The page margin. */
    static final double M = 14;
    /** Where a page after the first may start drawing, under {@link #runningHead}. */
    static final double NEXT_TOP = 34;
    /** The lowest a table row may reach, above the footer. */
    static final double BOTTOM = H - 20;

    static final Color INK = new Color(0x1A, 0x1A, 0x1A);
    static final Color MUTED = new Color(0x5F, 0x63, 0x68);
    static final Color LINE = new Color(0xC8, 0xCC, 0xD0);
    static final Color SHADE = new Color(0xF3, 0xF4, 0xF6);
    /** The navy of the logo's "Stock", which the company's name and the double rule are set in. */
    static final Color NAVY = new Color(0x03, 0x20, 0x4C);

    private static final double LOGO_MM = 20;

    private CompanyPaper() {
    }

    /** The company's lines under the wordmark: its address, then its tax code and contacts; none when all are null. */
    static List<String> companyLines(String address, String taxCode, String phone, String email) {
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

    /**
     * The letterhead, down to the double rule at {@code M + 22.4} mm.
     *
     * @param logo a PNG drawn into the page, or null for a letterhead without one
     * @param name the company's name, or null to leave its line out
     * @param box  the lines of the box at the top right, each a caption and its value
     */
    static void letterhead(PDPageContentStream out, Cell page, LabelFonts fonts, PDFont regular, PDFont bold,
                           PDImageXObject logo, String name, List<String> companyLines, String[][] box) throws IOException {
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

        if (name != null) {
            color(out, NAVY);
            String drawn = fonts.drawable(name);
            // The name is set as large as fits its column, from 13 pt down to 9 pt, then cut.
            float size = (float) Math.max(9, Math.min(13, 13 * textWidth / widthMm(bold, drawn, 13)));
            text(out, page, bold, size, cut(bold, drawn, textWidth, size), textLeft, M + 6);
        }
        color(out, MUTED);
        text(out, page, bold, 6.6f, cut(bold, caption("tagline"), textWidth, 6.6f), textLeft, M + 10.3);
        color(out, INK);
        double y = M + 14.3;
        for (String line : companyLines) {
            text(out, page, regular, 7.4f, cut(regular, fonts.drawable(line), textWidth, 7.4f), textLeft, y);
            y += 3.4;
        }

        out.setStrokingColor(INK);
        out.setLineWidth(points(0.25));
        page.rect(out, boxLeft, M - 1, boxWidth, 18);
        out.stroke();
        double boxLine = M + 3.6;
        for (String[] entry : box) {
            color(out, MUTED);
            text(out, page, regular, 7.6f, entry[0], boxLeft + 2.5, boxLine);
            color(out, INK);
            text(out, page, bold, 7.8f, cut(bold, fonts.drawable(entry[1]), boxWidth - 18.5, 7.8f), boxLeft + 16,
                    boxLine);
            boxLine += 5.2;
        }

        color(out, NAVY);
        page.rect(out, M, M + 21, W - 2 * M, 0.7);
        page.rect(out, M, M + 22.2, W - 2 * M, 0.2);
        out.fill();
    }

    /** The head of a page after the first: the title at the left, the number and "(continued)" at the right. */
    static void runningHead(PDPageContentStream out, Cell page, PDFont regular, PDFont bold, String title,
                            String number) throws IOException {
        color(out, INK);
        text(out, page, bold, 9.5f, title, M, M + 4);
        color(out, MUTED);
        String numbered = caption("number") + " " + number;
        text(out, page, regular, 8, numbered, W - M - widthMm(regular, numbered, 8), M + 4);
        String continued = caption("continued");
        text(out, page, regular, 7.5f, continued, W - M - widthMm(regular, continued, 7.5f), M + 8.5);
        color(out, NAVY);
        page.rect(out, M, M + 11.5, W - 2 * M, 0.5);
        out.fill();
    }

    /** A hair line across the foot, the paper's line at the left and "page x / N" at the right. */
    static void footer(PDPageContentStream out, Cell page, PDFont regular, String left, int number, int of)
            throws IOException {
        color(out, LINE);
        page.rect(out, M, H - 14, W - 2 * M, 0.2);
        out.fill();
        color(out, MUTED);
        String pageText = caption("page", number, of);
        double pageWidth = widthMm(regular, pageText, 7);
        text(out, page, regular, 7, cut(regular, left, W - 2 * M - pageWidth - 4, 7), M, H - 9.5);
        text(out, page, regular, 7, pageText, W - M - pageWidth, H - 9.5);
    }

    static void color(PDPageContentStream out, Color color) throws IOException {
        out.setNonStrokingColor(color);
    }

    /** The Vietnamese caption {@code label.lpn-list.<key>}, its {@code {n}} filled in. */
    static String caption(String key, Object... arguments) {
        return format("label.lpn-list." + key, arguments);
    }

    /** The Vietnamese caption {@code key}, its {@code {n}} filled in. */
    static String format(String key, Object... arguments) {
        String pattern = LabelCaptions.vietnamese(key);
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
