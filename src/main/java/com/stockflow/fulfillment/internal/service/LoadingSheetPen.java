package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.label.LabelFonts;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

import java.awt.Color;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The pen the loading sheet is drawn with: A4 pages, the label fonts (Noto Sans), and text that is always measured
 * and laid into a box it was given - wrapped at spaces, then at a code's hyphens, then between letters, never cut and
 * never let out of its box.
 *
 * <p>Why the sheet keeps a record of every piece of text it draws ({@link Ink}) and of the box each was meant to stay
 * in ({@link Zone}): a loading sheet is mostly a drawing, with numbers on cartons, captions on walls and codes in
 * narrow columns, and the way such a sheet goes wrong is two of them landing on each other - which no assertion on the
 * extracted text can see. With the record a test checks the geometry itself: no two pieces of text overlap, and each
 * stays inside its box and the page.</p>
 *
 * <p>The box of a piece of text runs from {@link #DESCENT} under its baseline to {@link #ASCENT} over it, enough for
 * a Vietnamese capital with two marks stacked over it; lines are set {@link #LEADING} apart, so the boxes of two lines
 * never meet.</p>
 */
final class LoadingSheetPen implements Closeable {

    static final float PAGE_WIDTH = PDRectangle.A4.getWidth();
    static final float PAGE_HEIGHT = PDRectangle.A4.getHeight();
    static final float ASCENT = 1.0f;
    static final float DESCENT = 0.26f;
    static final float LEADING = 1.3f;

    enum Align { LEFT, CENTRE, RIGHT }

    /** A piece of text as drawn: its page (from 0), what it says, the box it was laid into and its own box. */
    record Ink(int page, String text, String zone, Rectangle2D box) {
    }

    /** A box text was laid into. */
    record Zone(int page, String name, Rectangle2D box) {
    }

    /** A stretch of text in one weight and colour; a line mixes them ("Đơn <b>SO-…</b> · lô …"). */
    record Run(String text, boolean bold, Color colour) {

        static Run of(String text) {
            return new Run(text, false, Color.BLACK);
        }

        static Run bold(String text) {
            return new Run(text, true, Color.BLACK);
        }

        static Run muted(String text) {
            return new Run(text, false, MUTED);
        }
    }

    /** A line of runs, already measured. */
    record Line(List<Run> runs, float width) {
    }

    static final Color MUTED = new Color(0x6B7280);

    private final LabelFonts fonts;
    private final PDDocument document = new PDDocument();
    private final PDType0Font regular;
    private final PDType0Font bold;
    private final List<PDPage> pages = new ArrayList<>();
    private final List<Ink> inks = new ArrayList<>();
    private final List<Zone> zones = new ArrayList<>();
    private PDPageContentStream out;

    LoadingSheetPen(LabelFonts fonts) throws IOException {
        this.fonts = fonts;
        this.regular = PDType0Font.load(document, new ByteArrayInputStream(fonts.regular()), true);
        this.bold = PDType0Font.load(document, new ByteArrayInputStream(fonts.bold()), true);
    }

    // ---- pages --------------------------------------------------------------------------------------------------

    void newPage() throws IOException {
        if (out != null) {
            out.close();
        }
        current = -1;
        PDPage page = new PDPage(PDRectangle.A4);
        document.addPage(page);
        pages.add(page);
        out = new PDPageContentStream(document, page);
    }

    /** The page being drawn, from 0. */
    int page() {
        return pages.size() - 1;
    }

    int pageCount() {
        return pages.size();
    }

    /** Draws onto an earlier page: the heads and feet, once the page count is known. */
    void reopen(int index) throws IOException {
        if (out != null) {
            out.close();
        }
        out = new PDPageContentStream(document, pages.get(index), PDPageContentStream.AppendMode.APPEND, true);
        current = index;
    }

    private int current = -1;

    private int drawingPage() {
        return current >= 0 ? current : page();
    }

    byte[] save(String title) throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        document.getDocumentInformation().setTitle(fonts.drawable(title));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        document.save(bytes);
        return bytes.toByteArray();
    }

    List<Ink> inks() {
        return List.copyOf(inks);
    }

    List<Zone> zones() {
        return List.copyOf(zones);
    }

    @Override
    public void close() throws IOException {
        if (out != null) {
            out.close();
        }
        document.close();
    }

    // ---- text ---------------------------------------------------------------------------------------------------

    String drawable(String text) {
        return text == null ? "" : fonts.drawable(text);
    }

    float width(boolean heavy, float size, String text) throws IOException {
        return (heavy ? bold : regular).getStringWidth(drawable(text)) / 1000 * size;
    }

    void zone(String name, Rectangle2D box) {
        zones.add(new Zone(drawingPage(), name, box));
    }

    /** One piece of text at {@code x} on {@code baseline}, recorded with the box it must stay in. */
    void text(boolean heavy, float size, float x, float baseline, String text, Color colour, String zone)
            throws IOException {
        String drawn = drawable(text);
        if (drawn.isBlank()) {
            return;
        }
        out.beginText();
        out.setFont(heavy ? bold : regular, size);
        out.setNonStrokingColor(colour);
        out.newLineAtOffset(x, baseline);
        out.showText(drawn);
        out.endText();
        float w = width(heavy, size, drawn);
        inks.add(new Ink(drawingPage(), drawn, zone,
                new Rectangle2D.Float(x, baseline - DESCENT * size, w, (ASCENT + DESCENT) * size)));
    }

    /**
     * The runs broken into lines no wider than {@code width}: at spaces first; a word wider than a whole line (a long
     * SKU or code) after its hyphens, dots, slashes or commas; and only then between letters. Nothing is dropped.
     */
    List<Line> wrap(List<Run> runs, float size, float width) throws IOException {
        List<Run> words = new ArrayList<>();
        for (Run run : runs) {
            String text = drawable(run.text());
            int at = 0;
            while (at < text.length()) {
                int space = text.indexOf(' ', at);
                int end = space < 0 ? text.length() : space + 1;
                words.add(new Run(text.substring(at, end), run.bold(), run.colour()));
                at = end;
            }
        }
        List<Line> lines = new ArrayList<>();
        List<Run> line = new ArrayList<>();
        float used = 0;
        for (Run word : words) {
            float w = width(word.bold(), size, word.text().stripTrailing());
            if (used + w <= width + 0.01f) {
                line.add(word);
                used += width(word.bold(), size, word.text());
                continue;
            }
            if (!line.isEmpty()) {
                lines.add(measured(line, size));
                line = new ArrayList<>();
                used = 0;
            }
            if (w <= width + 0.01f) {
                line.add(word);
                used = width(word.bold(), size, word.text());
                continue;
            }
            for (String piece : pieces(word, size, width)) {
                Run part = new Run(piece, word.bold(), word.colour());
                if (!line.isEmpty()) {
                    lines.add(measured(line, size));
                    line = new ArrayList<>();
                }
                line.add(part);
                used = width(word.bold(), size, piece);
            }
        }
        if (!line.isEmpty()) {
            lines.add(measured(line, size));
        }
        if (lines.isEmpty()) {
            lines.add(new Line(List.of(), 0));
        }
        return lines;
    }

    /** A word too wide for a line, in pieces that each fit: after its separators where it has them, else anywhere. */
    private List<String> pieces(Run word, float size, float width) throws IOException {
        List<String> out = new ArrayList<>();
        String rest = word.text();
        while (!rest.isEmpty()) {
            if (width(word.bold(), size, rest.stripTrailing()) <= width + 0.01f) {
                out.add(rest);
                break;
            }
            int cut = -1;
            for (int i = 1; i < rest.length(); i++) {
                if (width(word.bold(), size, rest.substring(0, i)) > width + 0.01f) {
                    break;
                }
                char c = rest.charAt(i - 1);
                if (c == '-' || c == '·' || c == '/' || c == ',' || c == '.' || c == '_') {
                    cut = i;
                }
            }
            if (cut <= 0) {
                cut = 1;
                while (cut < rest.length() && width(word.bold(), size, rest.substring(0, cut + 1)) <= width + 0.01f) {
                    cut++;
                }
            }
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut);
        }
        return out;
    }

    private Line measured(List<Run> runs, float size) throws IOException {
        List<Run> trimmed = new ArrayList<>(runs);
        Run last = trimmed.removeLast();
        trimmed.add(new Run(last.text().stripTrailing(), last.bold(), last.colour()));
        float w = 0;
        for (Run run : trimmed) {
            w += width(run.bold(), size, run.text());
        }
        return new Line(List.copyOf(trimmed), w);
    }

    /** The height of {@code lines} lines of {@code size}. */
    static float height(int lines, float size) {
        return lines <= 0 ? 0 : (lines - 1) * LEADING * size + (ASCENT + DESCENT) * size;
    }

    /**
     * The runs wrapped to {@code width} and drawn from {@code top} down, in the zone {@code (x, top, width,
     * height)}; returns the height used.
     */
    float paragraph(List<Run> runs, float size, float x, float top, float width, Align align, String zone)
            throws IOException {
        List<Line> lines = wrap(runs, size, width);
        float h = height(lines.size(), size);
        zone(zone, new Rectangle2D.Float(x, top - h, width, h));
        lines(lines, size, x, top, width, align, zone);
        return h;
    }

    /** Lines already wrapped, from {@code top} down. */
    void lines(List<Line> lines, float size, float x, float top, float width, Align align, String zone)
            throws IOException {
        float baseline = top - ASCENT * size;
        for (Line line : lines) {
            float at = switch (align) {
                case LEFT -> x;
                case CENTRE -> x + (width - line.width()) / 2;
                case RIGHT -> x + width - line.width();
            };
            for (Run run : line.runs()) {
                text(run.bold(), size, at, baseline, run.text(), run.colour(), zone);
                at += width(run.bold(), size, run.text());
            }
            baseline -= LEADING * size;
        }
    }

    /**
     * The largest size from {@code max} down to {@code min}, by half points, at which {@code text} fits {@code width}
     * on one line; {@code min} when none does (the caller then wraps).
     */
    float fit(boolean heavy, String text, float max, float min, float width) throws IOException {
        for (float size = max; size > min; size -= 0.5f) {
            if (width(heavy, size, text) <= width) {
                return size;
            }
        }
        return min;
    }

    // ---- shapes -------------------------------------------------------------------------------------------------

    PDPageContentStream stream() {
        return out;
    }

    void fill(float x, float y, float w, float h, Color colour) throws IOException {
        out.setNonStrokingColor(colour);
        out.addRect(x, y, w, h);
        out.fill();
    }

    void frame(float x, float y, float w, float h, Color colour, float lineWidth) throws IOException {
        out.setStrokingColor(colour);
        out.setLineWidth(lineWidth);
        out.addRect(x, y, w, h);
        out.stroke();
    }

    void line(float x1, float y1, float x2, float y2, Color colour, float lineWidth) throws IOException {
        out.setStrokingColor(colour);
        out.setLineWidth(lineWidth);
        out.moveTo(x1, y1);
        out.lineTo(x2, y2);
        out.stroke();
    }

    /** A rectangle with rounded corners of radius {@code r}, filled and/or stroked (a null colour skips either). */
    void roundRect(float x, float y, float w, float h, float r, Color fill, Color stroke, float lineWidth)
            throws IOException {
        r = Math.min(r, Math.min(w, h) / 2);
        float k = 0.5523f * r;
        out.moveTo(x + r, y);
        out.lineTo(x + w - r, y);
        out.curveTo(x + w - r + k, y, x + w, y + r - k, x + w, y + r);
        out.lineTo(x + w, y + h - r);
        out.curveTo(x + w, y + h - r + k, x + w - r + k, y + h, x + w - r, y + h);
        out.lineTo(x + r, y + h);
        out.curveTo(x + r - k, y + h, x, y + h - r + k, x, y + h - r);
        out.lineTo(x, y + r);
        out.curveTo(x, y + r - k, x + r - k, y, x + r, y);
        out.closePath();
        paint(fill, stroke, lineWidth);
    }

    /** A polygon (closed path) filled and/or stroked; a dash pattern of null draws it solid. */
    void shape(Path2D path, Color fill, Color stroke, float lineWidth, float[] dash) throws IOException {
        double[] c = new double[6];
        for (PathIterator it = path.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO -> out.moveTo((float) c[0], (float) c[1]);
                case PathIterator.SEG_LINETO -> out.lineTo((float) c[0], (float) c[1]);
                case PathIterator.SEG_CLOSE -> out.closePath();
                default -> throw new IllegalArgumentException("polygons only");
            }
        }
        if (dash != null) {
            out.setLineDashPattern(dash, 0);
        }
        paint(fill, stroke, lineWidth);
        if (dash != null) {
            out.setLineDashPattern(new float[0], 0);
        }
    }

    private void paint(Color fill, Color stroke, float lineWidth) throws IOException {
        if (fill != null) {
            out.setNonStrokingColor(fill);
        }
        if (stroke != null) {
            out.setStrokingColor(stroke);
            out.setLineWidth(lineWidth);
            out.setLineJoinStyle(1);
        }
        if (fill != null && stroke != null) {
            out.fillAndStroke();
        } else if (fill != null) {
            out.fill();
        } else if (stroke != null) {
            out.stroke();
        }
    }
}
