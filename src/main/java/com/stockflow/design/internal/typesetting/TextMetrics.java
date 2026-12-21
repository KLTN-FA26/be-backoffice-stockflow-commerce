package com.stockflow.design.internal.typesetting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * How big a text element is, laid out as the studio lays it out ({@code render/text-layout.ts}): lines split on
 * {@code \n} only, each as wide as its letters' advances plus the kerning between them plus the letter spacing between
 * its graphemes; the box as wide as the widest line and {@code lines × lineHeight × size} tall, centred on the anchor.
 *
 * <p>The widths are the studio's own: {@code design/font-metrics.json.gz} is measured in the browser with the studio's
 * canvas ({@code stockflow-storefront/scripts/font-metrics.browser.js}), for every face the studio offers - weight 400
 * and 700, italic where the family has one. What the table cannot say - a font it does not hold, a letter outside the
 * latin and Vietnamese ones the studio loads (an emoji, drawn by the browser in some other font) - leaves the text
 * unmeasured, and the caller falls back to its anchor.</p>
 *
 * <p>Not in {@code internal.domain}: it reads its table with Jackson, which the domain may not depend on
 * ({@code ArchitectureTest.domainDoesNotDependOnFrameworks}). The domain's preflight calls it as a pure function.</p>
 */
public final class TextMetrics {

    private static final String RESOURCE = "/design/font-metrics.json.gz";
    private static final double MM_PER_PT = 25.4 / 72;

    /** A text's box in its own frame before scale, centred on its anchor, in mm. */
    public record Size(double widthMm, double heightMm) {
    }

    private record Face(double unitsPerEm, Map<Integer, Integer> advances, Map<Long, Integer> kerning) {
    }

    private static final class Table {
        private static final Map<String, Face> FACES = load();
    }

    private TextMetrics() {
    }

    /**
     * The box of a text element as the studio sizes it, or empty when it cannot be measured here. {@code bold} picks
     * weight 700; {@code italic} applies only where the family has an italic face, as the studio does.
     */
    public static Optional<Size> measure(String fontCode, boolean bold, boolean italic, double sizePt, double lineHeight,
                                  double letterSpacingEm, String content) {
        Map<String, Face> faces = Table.FACES;
        String weight = bold ? "700" : "400";
        Face face = italic ? faces.get(fontCode + "|italic|" + weight) : null;
        if (face == null) {
            face = faces.get(fontCode + "|normal|" + weight);
        }
        if (face == null) {
            return Optional.empty();
        }
        double fontSizeMm = sizePt * MM_PER_PT;
        String[] lines = content.split("\n", -1);
        double widest = 0;
        for (String line : lines) {
            Double em = lineEm(face, Normalizer.normalize(line, Normalizer.Form.NFC));
            if (em == null) {
                return Optional.empty();
            }
            int gaps = Math.max(0, graphemes(line) - 1);
            widest = Math.max(widest, Math.max(0, em * fontSizeMm + gaps * letterSpacingEm * fontSizeMm));
        }
        return Optional.of(new Size(widest, lines.length * lineHeight * fontSizeMm));
    }

    /** A line's width in ems: its letters' advances and the kerning of each pair, or null on a letter not in the face. */
    private static Double lineEm(Face face, String line) {
        double units = 0;
        int previous = -1;
        for (int i = 0; i < line.length(); ) {
            int cp = line.codePointAt(i);
            i += Character.charCount(cp);
            Integer advance = face.advances().get(cp);
            if (advance == null) {
                return null;
            }
            units += advance;
            if (previous >= 0) {
                units += face.kerning().getOrDefault(pair(previous, cp), 0);
            }
            previous = cp;
        }
        return units / face.unitsPerEm();
    }

    /** Letters a reader sees: a letter and its combining marks are one, as the studio counts them. */
    private static int graphemes(String line) {
        BreakIterator it = BreakIterator.getCharacterInstance();
        it.setText(line);
        int count = 0;
        while (it.next() != BreakIterator.DONE) {
            count++;
        }
        return count;
    }

    private static long pair(int a, int b) {
        return ((long) a << 32) | b;
    }

    private static Map<String, Face> load() {
        try (InputStream in = TextMetrics.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                return Map.of();
            }
            JsonNode faces = new ObjectMapper().readTree(new GZIPInputStream(in)).path("faces");
            Map<String, Face> loaded = new HashMap<>();
            faces.properties().forEach(entry -> {
                JsonNode face = entry.getValue();
                Map<Integer, Integer> advances = new HashMap<>();
                face.path("advances").properties()
                        .forEach(a -> advances.put(Integer.parseInt(a.getKey()), a.getValue().asInt()));
                Map<Long, Integer> kerning = new HashMap<>();
                face.path("kerning").properties().forEach(k -> {
                    String[] cps = k.getKey().split(",");
                    kerning.put(pair(Integer.parseInt(cps[0]), Integer.parseInt(cps[1])), k.getValue().asInt());
                });
                loaded.put(entry.getKey(), new Face(face.path("unitsPerEm").asDouble(), Map.copyOf(advances),
                        Map.copyOf(kerning)));
            });
            return Map.copyOf(loaded);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + RESOURCE, e);
        }
    }
}
