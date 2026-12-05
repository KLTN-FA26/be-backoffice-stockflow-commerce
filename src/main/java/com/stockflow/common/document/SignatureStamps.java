package com.stockflow.common.document;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdfwriter.ContentStreamWriter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The "signed" stamp drawn in the signature room of a party that signed a paper electronically - a box in the
 * company's green ({@link DocumentParts#ACCENT}) with a tick, a heading ("ĐÃ KÝ") and a few lines under it (who signed,
 * when) - on a COPY of the paper, made to be read and printed. The paper itself, the one the parties signed, is never
 * touched: a stamp is drawn over a new file.
 *
 * <p>How the room is found: {@link BusinessDocument} draws signature blocks {@link BusinessDocument.Signatures#marked
 * marked} with two kinds of marked content - invisible, so the paper reads and prints exactly as an unmarked one: an
 * empty {@code /StockflowSigningRoom} sequence naming the block's index and its room (the space between the caption
 * and the bottom of the name line), and {@code /StockflowReplacedByStamp} sequences around what a stamp makes untrue
 * or doubled: the caption over the room when it only asks for a signature ("(Ký, ghi rõ họ tên, đóng dấu)": it is
 * made) and the name printed under it (the box names who signed; a second name reads as two signatures). Stamping a block
 * draws the box in that room and removes those sequences from the page. A block that is not stamped keeps its
 * caption, room and name as drawn. A paper with no marked room - drawn before the marks existed, or by a kit that does
 * not mark - is answered with empty, and the caller shows the paper as it is.</p>
 *
 * <p>The stamps of one paper are drawn the same size - the tallest one's - so two side by side look balanced; the text
 * is made smaller, never cut, until a box fits its room, and only a line still too wide at the smallest size is
 * shortened with an ellipsis. The box reads in black and white: the border, the tick and the rule under the heading
 * carry the meaning, not the colour.</p>
 */
@Component
public class SignatureStamps {

    static final COSName ROOM = COSName.getPDFName("StockflowSigningRoom");
    static final COSName REPLACED = COSName.getPDFName("StockflowReplacedByStamp");
    private static final COSName BLOCK = COSName.getPDFName("Block");
    private static final COSName RECT = COSName.getPDFName("Rect");

    private static final float WIDTH = BusinessDocument.mm(62);
    private static final float HEADING_SIZE = 11.5f;
    private static final float LINE_SIZE = 10;
    private static final float SMALLEST = 7;
    private static final float PAD = 5;
    private static final Color MUTED = new Color(0x33, 0x33, 0x33);

    /**
     * One line of a stamp: a label in regular type and its value in bold after a space ("Ký bởi:" "Nguyễn Văn An").
     *
     * @param label may be empty; never null
     */
    public record Line(String label, String value) {
    }

    /** What a stamp says: its heading in capitals ("ĐÃ KÝ") and its lines, top to bottom. */
    public record Stamp(String heading, List<Line> lines) {

        public Stamp {
            lines = List.copyOf(lines);
        }
    }

    private final DocumentFonts fonts;

    public SignatureStamps(DocumentFonts fonts) {
        this.fonts = fonts;
    }

    /**
     * A copy of {@code pdf} with each stamp drawn in the room of the signature block it is keyed by (the block's index
     * from the left, from 0) and that block's name taken away.
     *
     * @return the copy, or empty when the paper has none of those blocks marked - there is then nothing to stamp
     */
    public Optional<byte[]> stamp(byte[] pdf, Map<Integer, Stamp> stamps) {
        if (stamps.isEmpty()) {
            return Optional.empty();
        }
        try (PDDocument document = Loader.loadPDF(pdf)) {
            Map<Style, PDFont> loaded = new EnumMap<>(Style.class);
            boolean stamped = false;
            for (PDPage page : document.getPages()) {
                Map<Integer, PDRectangle> rooms = rooms(page, stamps.keySet());
                if (rooms.isEmpty()) {
                    continue;
                }
                removeReplaced(document, page, rooms.keySet());
                Box box = box(document, loaded, rooms, stamps);
                try (PDPageContentStream out = new PDPageContentStream(document, page,
                        PDPageContentStream.AppendMode.APPEND, true, true)) {
                    for (Map.Entry<Integer, PDRectangle> room : rooms.entrySet()) {
                        draw(out, box, room.getValue(), stamps.get(room.getKey()));
                    }
                }
                stamped = true;
            }
            if (!stamped) {
                return Optional.empty();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(pdf.length + 16_384);
            document.save(out);
            return Optional.of(out.toByteArray());
        } catch (IOException ex) {
            throw new UncheckedIOException("The signature stamps could not be drawn", ex);
        }
    }

    // ---- marking, while the paper is drawn ---------------------------------------------------------------------------

    /** Tags block {@code index}'s room: an empty marked-content sequence carrying where it is. */
    static void markRoom(PDPageContentStream out, int index, float x, float y, float width, float height)
            throws IOException {
        COSDictionary properties = new COSDictionary();
        properties.setInt(BLOCK, index);
        COSArray rect = new COSArray();
        for (float value : new float[] {x, y, width, height}) {
            rect.add(new COSFloat(value));
        }
        properties.setItem(RECT, rect);
        out.beginMarkedContent(ROOM, PDPropertyList.create(properties));
        out.endMarkedContent();
    }

    /**
     * Opens a sequence of block {@code index} that its stamp takes away - its caption, its name; the caller closes it
     * once that is drawn.
     */
    static void beginReplaced(PDPageContentStream out, int index) throws IOException {
        COSDictionary properties = new COSDictionary();
        properties.setInt(BLOCK, index);
        out.beginMarkedContent(REPLACED, PDPropertyList.create(properties));
    }

    // ---- reading the marks -------------------------------------------------------------------------------------------

    /** The rooms marked on {@code page} of the blocks wanted, by index. */
    private static Map<Integer, PDRectangle> rooms(PDPage page, Set<Integer> wanted) throws IOException {
        Map<Integer, PDRectangle> rooms = new HashMap<>();
        PDResources resources = page.getResources();
        if (resources == null) {
            return rooms;
        }
        List<Object> tokens = new PDFStreamParser(page).parse();
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i) instanceof Operator op && "BDC".equals(op.getName()) && i >= 2
                    && ROOM.equals(tokens.get(i - 2))) {
                COSDictionary properties = properties(resources, tokens.get(i - 1));
                if (properties == null) {
                    continue;
                }
                int block = properties.getInt(BLOCK, -1);
                if (wanted.contains(block) && properties.getDictionaryObject(RECT) instanceof COSArray rect
                        && rect.size() == 4) {
                    rooms.put(block, new PDRectangle(number(rect, 0), number(rect, 1), number(rect, 2),
                            number(rect, 3)));
                }
            }
        }
        return rooms;
    }

    private static COSDictionary properties(PDResources resources, Object operand) {
        if (operand instanceof COSDictionary inline) {
            return inline;
        }
        if (operand instanceof COSName name) {
            PDPropertyList list = resources.getProperties(name);
            return list == null ? null : list.getCOSObject();
        }
        return null;
    }

    private static float number(COSArray array, int index) {
        return array.getObject(index) instanceof COSNumber number ? number.floatValue() : 0;
    }

    /**
     * Rewrites {@code page}'s content without the sequences {@code blocks}' stamps replace: everything from their
     * {@code BDC} to the matching {@code EMC}. The rest is written back token for token.
     */
    private static void removeReplaced(PDDocument document, PDPage page, Set<Integer> blocks) throws IOException {
        PDResources resources = page.getResources();
        List<Object> tokens = new PDFStreamParser(page).parse();
        List<Object> kept = new ArrayList<>(tokens.size());
        int operandsFrom = 0;
        int skipping = 0;
        boolean removed = false;
        for (int i = 0; i < tokens.size(); i++) {
            if (!(tokens.get(i) instanceof Operator op)) {
                continue;
            }
            List<Object> instruction = tokens.subList(operandsFrom, i + 1);
            operandsFrom = i + 1;
            String name = op.getName();
            if (skipping > 0) {
                if ("BDC".equals(name) || "BMC".equals(name)) {
                    skipping++;
                } else if ("EMC".equals(name)) {
                    skipping--;
                }
                continue;
            }
            if ("BDC".equals(name) && instruction.size() == 3 && REPLACED.equals(instruction.get(0))) {
                COSDictionary properties = properties(resources, instruction.get(1));
                if (properties != null && blocks.contains(properties.getInt(BLOCK, -1))) {
                    skipping = 1;
                    removed = true;
                    continue;
                }
            }
            kept.addAll(instruction);
        }
        if (!removed) {
            return;
        }
        PDStream stream = new PDStream(document);
        try (OutputStream out = stream.createOutputStream(COSName.FLATE_DECODE)) {
            new ContentStreamWriter(out).writeTokens(kept);
        }
        page.setContents(stream);
    }

    // ---- drawing ---------------------------------------------------------------------------------------------------

    /** The size every stamp on a page is drawn at, and the type sizes that fit it. */
    private record Box(float width, float height, float headingSize, float lineSize, PDFont regular, PDFont bold) {
    }

    private Box box(PDDocument document, Map<Style, PDFont> loaded, Map<Integer, PDRectangle> rooms,
                    Map<Integer, Stamp> stamps) throws IOException {
        PDFont regular = font(document, loaded, Style.REGULAR);
        PDFont bold = font(document, loaded, Style.BOLD);
        float roomWidth = Float.MAX_VALUE;
        float roomHeight = Float.MAX_VALUE;
        int lines = 0;
        for (Map.Entry<Integer, PDRectangle> room : rooms.entrySet()) {
            roomWidth = Math.min(roomWidth, room.getValue().getWidth());
            roomHeight = Math.min(roomHeight, room.getValue().getHeight());
            lines = Math.max(lines, stamps.get(room.getKey()).lines().size());
        }
        float width = Math.min(WIDTH, roomWidth - 4);
        float scale = 1;
        while (height(lines, HEADING_SIZE * scale, LINE_SIZE * scale) > roomHeight - 4
                && LINE_SIZE * scale > SMALLEST) {
            scale -= 0.05f;
        }
        return new Box(width, height(lines, HEADING_SIZE * scale, LINE_SIZE * scale), HEADING_SIZE * scale,
                LINE_SIZE * scale, regular, bold);
    }

    private static float height(int lines, float headingSize, float lineSize) {
        return PAD + headingSize * 1.25f + 4 + lines * lineSize * 1.3f + PAD - 2;
    }

    private void draw(PDPageContentStream out, Box box, PDRectangle room, Stamp stamp) throws IOException {
        float x = room.getLowerLeftX() + (room.getWidth() - box.width()) / 2;
        float y = room.getLowerLeftY() + (room.getHeight() - box.height()) / 2;
        float radius = 4;

        out.saveGraphicsState();
        out.setStrokingColor(DocumentParts.ACCENT);
        out.setNonStrokingColor(DocumentParts.ACCENT);
        out.setLineWidth(1.4f);
        roundedRectangle(out, x, y, box.width(), box.height(), radius);
        out.stroke();

        // The heading: a ticked circle, then the words, on a rule.
        float headingBaseline = y + box.height() - PAD - box.headingSize() * 0.9f;
        float circle = box.headingSize() * 0.5f;
        float circleX = x + PAD + circle;
        float circleY = headingBaseline + box.headingSize() * 0.32f;
        out.setLineWidth(1.1f);
        circle(out, circleX, circleY, circle);
        out.stroke();
        out.setLineWidth(1.4f);
        out.moveTo(circleX - circle * 0.48f, circleY + circle * 0.02f);
        out.lineTo(circleX - circle * 0.12f, circleY - circle * 0.38f);
        out.lineTo(circleX + circle * 0.52f, circleY + circle * 0.40f);
        out.stroke();
        float textLeft = x + PAD + 2 * circle + 4;
        String heading = fit(box.bold(), box.headingSize(), stamp.heading(), x + box.width() - PAD - textLeft);
        text(out, box.bold(), box.headingSize(), textLeft, headingBaseline, heading, DocumentParts.ACCENT);
        float rule = headingBaseline - box.headingSize() * 0.3f - 1.5f;
        out.setLineWidth(0.7f);
        out.moveTo(x + PAD, rule);
        out.lineTo(x + box.width() - PAD, rule);
        out.stroke();

        float baseline = rule - box.lineSize() * 1.15f;
        float textRoom = box.width() - 2 * PAD;
        for (Line line : stamp.lines()) {
            String label = line.label().isBlank() ? "" : fonts.drawable(line.label().strip()) + " ";
            float labelWidth = width(box.regular(), box.lineSize(), label);
            String value = fit(box.bold(), box.lineSize(), line.value(), textRoom - labelWidth);
            text(out, box.regular(), box.lineSize(), x + PAD, baseline, label, MUTED);
            text(out, box.bold(), box.lineSize(), x + PAD + labelWidth, baseline, value, Color.BLACK);
            baseline -= box.lineSize() * 1.3f;
        }
        out.restoreGraphicsState();
    }

    private void text(PDPageContentStream out, PDFont font, float size, float x, float baseline, String text,
                      Color colour) throws IOException {
        out.setNonStrokingColor(colour);
        out.beginText();
        out.setFont(font, size);
        out.newLineAtOffset(x, baseline);
        out.showText(text);
        out.endText();
    }

    /** {@code text} drawable and shortened with an ellipsis until it fits {@code room}. */
    private String fit(PDFont font, float size, String text, float room) throws IOException {
        String drawable = fonts.drawable(text == null ? "" : text);
        if (width(font, size, drawable) <= room) {
            return drawable;
        }
        String kept = drawable;
        while (kept.length() > 1 && width(font, size, kept + "...") > room) {
            kept = kept.substring(0, kept.length() - 1);
        }
        return kept.stripTrailing() + "...";
    }

    private static float width(PDFont font, float size, String text) throws IOException {
        return font.getStringWidth(text) / 1000 * size;
    }

    private PDFont font(PDDocument document, Map<Style, PDFont> loaded, Style style) throws IOException {
        PDFont font = loaded.get(style);
        if (font == null) {
            font = PDType0Font.load(document, new ByteArrayInputStream(fonts.bytes(style)), true);
            loaded.put(style, font);
        }
        return font;
    }

    private static void roundedRectangle(PDPageContentStream out, float x, float y, float w, float h, float r)
            throws IOException {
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
    }

    private static void circle(PDPageContentStream out, float cx, float cy, float r) throws IOException {
        float k = 0.5523f * r;
        out.moveTo(cx + r, cy);
        out.curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r);
        out.curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy);
        out.curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r);
        out.curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy);
        out.closePath();
    }
}
