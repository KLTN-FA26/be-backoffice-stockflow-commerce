package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.DesignDocumentRules.Ink;
import com.stockflow.design.internal.domain.DesignDocumentRules.PrintBlock;
import com.stockflow.design.internal.domain.LayoutPreflight.PlacedImage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The inks a layout really needs (kltn-docs 12 BR-05, settled 2026-12-24): the ink list the studio saved, corrected by
 * what the server read in the images. The customer declares nothing about an image, so nothing the browser says of one
 * is believed where the server could read it:
 *
 * <ul>
 *   <li>every colour measured in a flat (or not quite flat) image is an ink; one within {@link RasterAnalysis#TOLERANCE}
 *       of an ink already listed is that ink, unless one of the two is white and the other is not; so is one that is
 *       black where that ink is black, however far apart ({@link HexColour#nearBlack}, settled 2026-12-25);</li>
 *   <li>a photo or a gradient brings no ink of its own, only the process colours ({@link PrintColours}) - and a white
 *       one when it has white areas;</li>
 *   <li>under a method without white ink the white of an image is no ink: it is left bare, the stock showing through,
 *       as printers do, and the studio tells the customer (settled 2026-12-24). A white text, drawing or background is
 *       the design's own and stays an ink, which {@link PrintColours} refuses;</li>
 *   <li>an ink only a measured image claims, which the reading does not show, is dropped; one it shows keeps the name
 *       and the marks the customer gave it, except the white mark: its colour says that. Where a text or a drawing is
 *       of nearly that colour, the image is printed with its ink, whichever of the two was placed first; an ink the
 *       customer named stays.</li>
 * </ul>
 *
 * <p>An image the server could not read keeps what the studio wrote for it. The studio counts the same way
 * ({@code engine/document/image-inks.ts}).</p>
 *
 * @param block      the print block with those inks
 * @param continuous whether a visible image is continuous: as measured, or as declared when it was not
 */
record LayoutInks(PrintBlock block, boolean continuous) {

    private static final String WHITE = "#FFFFFF";

    /** @param whiteInk whether the print method has white ink */
    static LayoutInks of(Object document, PrintBlock block, List<PlacedImage> images,
                         Map<String, ImageAnalysis> readings, boolean whiteInk) {
        Set<String> claimed = new HashSet<>();
        Set<String> painted = paintedColours(document);
        Set<String> used = new HashSet<>(painted);
        List<String> measured = new ArrayList<>();
        boolean continuous = false;
        for (PlacedImage image : images) {
            ImageAnalysis reading = readings.get(image.assetId());
            boolean read = reading != null && reading.analysed();
            image.inks().forEach(hex -> (read ? claimed : used).add(upper(hex)));
            continuous |= tone(image.tone(), reading) == ImageTone.CONTINUOUS;
            if (read && reading.tone() != ImageTone.CONTINUOUS) {
                measured.addAll(reading.dominantColours());
            } else if (read && reading.nearWhite()) {
                measured.add(WHITE);
            }
        }
        if (!whiteInk) {
            measured.removeIf(hex -> HexColour.parse(hex).map(HexColour::nearWhite).orElse(false));
        }
        List<Ink> paints = block.inks().stream().filter(ink -> painted.contains(ink.hex())).toList();
        List<Ink> inks = new ArrayList<>();
        for (Ink ink : block.inks()) {
            if (!claimed.contains(ink.hex()) || used.contains(ink.hex())) {
                inks.add(ink);
                continue;
            }
            Ink unmarked = new Ink(ink.hex(), ink.name(), ink.ref(), false, ink.spot(), ink.special());
            boolean named = ink.name() != null || ink.ref() != null;
            // Not one an ink kept above already prints: a logo's two blacks, listed apart before.
            if (measured.stream().anyMatch(hex -> isSame(unmarked, hex)
                    && (named || Stream.concat(paints.stream(), inks.stream()).noneMatch(kept -> isSame(kept, hex))))) {
                inks.add(unmarked);
            }
        }
        for (String hex : measured) {
            if (inks.stream().noneMatch(ink -> isSame(ink, hex))) {
                inks.add(new Ink(hex, null, null, false, false, false));
            }
        }
        return new LayoutInks(new PrintBlock(block.methodCode(), block.layout(), block.underbase(), inks), continuous);
    }

    /** An image's tone: the server's reading, or what the layout says when it could not be read. */
    static ImageTone tone(ImageTone declared, ImageAnalysis reading) {
        return reading != null && reading.analysed() ? reading.tone() : declared;
    }

    /** Whether a measured colour is printed with {@code ink}: both white, or neither and both black or close enough. */
    private static boolean isSame(Ink ink, String measured) {
        Optional<HexColour> a = HexColour.parse(ink.hex());
        Optional<HexColour> b = HexColour.parse(measured);
        if (a.isEmpty() || b.isEmpty() || PrintColours.isWhite(ink) != b.get().nearWhite()) {
            return false;
        }
        return b.get().nearWhite() || a.get().nearBlack() && b.get().nearBlack()
                || a.get().distance(b.get()) <= RasterAnalysis.TOLERANCE;
    }

    /** The colours visible texts, strokes, library drawings and the backgrounds set, upper-case. */
    private static Set<String> paintedColours(Object document) {
        Set<String> colours = new HashSet<>();
        if (!(document instanceof Map<?, ?> root) || !(root.get("surfaces") instanceof Map<?, ?> surfaces)) {
            return colours;
        }
        for (Object surface : surfaces.values()) {
            if (!(surface instanceof Map<?, ?> content)) {
                continue;
            }
            addPaint(content.get("background"), colours);
            if (content.get("elements") instanceof List<?> elements) {
                for (Object item : elements) {
                    if (item instanceof Map<?, ?> element && !Boolean.TRUE.equals(element.get("hidden"))) {
                        addPaint(element, colours);
                        addPaint(element.get("outline"), colours);
                        addPaint(element.get("base"), colours);
                        if (element.get("strokes") instanceof List<?> strokes) {
                            strokes.stream().filter(stroke -> stroke instanceof Map<?, ?> drawn
                                    && !"erase".equals(drawn.get("mode"))).forEach(stroke -> addPaint(stroke, colours));
                        }
                    }
                }
            }
        }
        return colours;
    }

    /** {@code color} and {@code colors} of one painted thing. */
    private static void addPaint(Object painted, Set<String> colours) {
        if (!(painted instanceof Map<?, ?> thing)) {
            return;
        }
        if (thing.get("color") instanceof String hex) {
            colours.add(upper(hex));
        }
        if (thing.get("colors") instanceof List<?> list) {
            list.forEach(value -> {
                if (value instanceof String hex) {
                    colours.add(upper(hex));
                }
            });
        }
    }

    private static String upper(String hex) {
        return hex.toUpperCase(Locale.ROOT);
    }
}
