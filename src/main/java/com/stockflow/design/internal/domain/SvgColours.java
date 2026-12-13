package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * The inks of an SVG, read from its markup rather than from a rendering (KE-HOACH §10.1 V22): every {@code fill},
 * {@code stroke} and gradient {@code stop-color} it names, in attributes, in {@code style} and in {@code <style>}.
 * A vector's colours are written down, so this count is sure where a raster's is an estimate - near colours are still
 * merged within the raster's tolerance, as the studio merges them, so the two compare.
 *
 * <p>Parsing is closed to the outside: no external entity, DTD, schema or XInclude is ever fetched, and JAXP's secure
 * processing caps entity expansion. A DOCTYPE is allowed because Illustrator writes one; it is never resolved.
 * Element count is capped at {@value #MAX_ELEMENTS}.</p>
 *
 * <p>Tone: a gradient makes it continuous; an embedded raster, or a colour this reader cannot name, makes it unsure.
 * Colours inside {@code <mask>}, {@code <clipPath>} and metadata are no inks and are skipped. A shape with no fill
 * anywhere up its ancestry is painted black, as SVG says - unless a stylesheet may be colouring it by class.</p>
 */
final class SvgColours {

    static final int MAX_ELEMENTS = 100_000;

    private static final Pattern CSS_DECLARATION = Pattern.compile(
            "(fill|stroke|stop-color)\\s*:\\s*([^;}!]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RGB_FUNCTION = Pattern.compile(
            "rgba?\\(\\s*([\\d.]+%?)\\s*[, ]\\s*([\\d.]+%?)\\s*[, ]\\s*([\\d.]+%?)\\s*(?:[,/]\\s*([\\d.]+%?)\\s*)?\\)");
    private static final List<String> SHAPES = List.of("path", "rect", "circle", "ellipse", "polygon", "polyline",
            "text");
    private static final List<String> NOT_INK = List.of("mask", "clippath", "metadata", "title", "desc", "script");
    private static final Map<String, Integer> NAMED = Map.ofEntries(
            Map.entry("black", 0x000000), Map.entry("white", 0xFFFFFF), Map.entry("red", 0xFF0000),
            Map.entry("lime", 0x00FF00), Map.entry("green", 0x008000), Map.entry("blue", 0x0000FF),
            Map.entry("yellow", 0xFFFF00), Map.entry("cyan", 0x00FFFF), Map.entry("aqua", 0x00FFFF),
            Map.entry("magenta", 0xFF00FF), Map.entry("fuchsia", 0xFF00FF), Map.entry("silver", 0xC0C0C0),
            Map.entry("gray", 0x808080), Map.entry("grey", 0x808080), Map.entry("maroon", 0x800000),
            Map.entry("olive", 0x808000), Map.entry("purple", 0x800080), Map.entry("teal", 0x008080),
            Map.entry("navy", 0x000080), Map.entry("orange", 0xFFA500), Map.entry("pink", 0xFFC0CB),
            Map.entry("brown", 0xA52A2A), Map.entry("gold", 0xFFD700));

    private SvgColours() {
    }

    static ImageAnalysis analyse(byte[] content) {
        try {
            Document document = parser().parse(new ByteArrayInputStream(content));
            Element root = document.getDocumentElement();
            if (root == null || !"svg".equals(local(root))) {
                return ImageAnalysis.unsure(Format.SVG, UnsureReason.UNREADABLE);
            }
            Walk walk = new Walk();
            walk.styleSheets(document);
            if (!walk.visit(root, null)) {
                return ImageAnalysis.unsure(Format.SVG, UnsureReason.TOO_LARGE);
            }
            return walk.result();
        } catch (Exception | StackOverflowError unreadable) {
            // StackOverflowError too: nesting is the uploader's to choose, and it must end as "unsure", not as a 500.
            return ImageAnalysis.unsure(Format.SVG, UnsureReason.UNREADABLE);
        }
    }

    private static DocumentBuilder parser() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(true);
        factory.setValidating(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        // Belt and braces: whatever still asks for an entity gets nothing, and a parse error is not printed to stderr.
        builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
        builder.setErrorHandler(new DefaultHandler() {
            @Override
            public void fatalError(org.xml.sax.SAXParseException e) throws SAXException {
                throw e;
            }
        });
        return builder;
    }

    private static String local(Node node) {
        String name = node.getLocalName() != null ? node.getLocalName() : node.getNodeName();
        int colon = name.indexOf(':');
        return (colon >= 0 ? name.substring(colon + 1) : name).toLowerCase(Locale.ROOT);
    }

    private static final class Walk {
        /** Colour → uses; a TreeMap so equal counts list in a fixed order. */
        private final Map<String, Integer> uses = new TreeMap<>();
        private boolean gradient;
        private boolean raster;
        private boolean unknownColour;
        private boolean styleSheetFill;
        private int elements;

        void styleSheets(Document document) {
            NodeList styles = document.getElementsByTagNameNS("*", "style");
            for (int i = 0; i < styles.getLength(); i++) {
                Matcher m = CSS_DECLARATION.matcher(styles.item(i).getTextContent());
                while (m.find()) {
                    if ("fill".equalsIgnoreCase(m.group(1))) {
                        styleSheetFill = true;
                    }
                    paint(m.group(2));
                }
            }
        }

        /** False when the document has more elements than are read. */
        boolean visit(Element element, String inheritedFill) {
            if (++elements > MAX_ELEMENTS) {
                return false;
            }
            String name = local(element);
            if (NOT_INK.contains(name) || "style".equals(name)) {
                return true;
            }
            if ("lineargradient".equals(name) || "radialgradient".equals(name)) {
                gradient = true;
            }
            if ("image".equals(name)) {
                raster = true;
            }
            Map<String, String> declared = declarations(element);
            String fill = declared.containsKey("fill") ? declared.get("fill") : inheritedFill;
            if (declared.containsKey("fill")) {
                paint(declared.get("fill"));
            } else if (SHAPES.contains(name) && fill == null
                    && !(styleSheetFill && element.hasAttribute("class"))) {
                count("#000000");
            }
            if (declared.containsKey("stroke")) {
                paint(declared.get("stroke"));
            }
            if (declared.containsKey("stop-color")) {
                paint(declared.get("stop-color"));
            }
            for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element childElement && !visit(childElement, fill)) {
                    return false;
                }
            }
            return true;
        }

        /** The element's own paint properties: its {@code style} wins over its attributes, as in CSS. */
        private static Map<String, String> declarations(Element element) {
            Map<String, String> declared = new TreeMap<>();
            for (String property : List.of("fill", "stroke", "stop-color")) {
                if (element.hasAttribute(property)) {
                    declared.put(property, element.getAttribute(property));
                }
            }
            Matcher m = CSS_DECLARATION.matcher(element.getAttribute("style"));
            while (m.find()) {
                declared.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2));
            }
            return declared;
        }

        private void paint(String value) {
            String v = value.trim().toLowerCase(Locale.ROOT);
            if (v.isEmpty() || v.equals("none") || v.equals("transparent") || v.equals("inherit")) {
                return;
            }
            if (v.startsWith("url(")) {
                gradient = true;
                return;
            }
            Optional<HexColour> colour = colour(v);
            if (colour.isPresent()) {
                count(colour.get().hex());
            } else {
                // currentColor, a system colour, a keyword not in the list: an ink nobody can name from here.
                unknownColour = true;
            }
        }

        private void count(String hex) {
            uses.merge(hex, 1, Integer::sum);
        }

        ImageAnalysis result() {
            if (uses.isEmpty()) {
                return ImageAnalysis.unsure(Format.SVG, UnsureReason.NOTHING_PAINTED);
            }
            // Merge near colours as the raster clustering does: most used first, into the nearest within tolerance.
            List<Map.Entry<String, Integer>> byUse = new ArrayList<>(uses.entrySet());
            byUse.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(e -> -e.getValue())
                    .thenComparing(Map.Entry::getKey));
            List<HexColour> inks = new ArrayList<>();
            boolean nearWhite = false;
            for (Map.Entry<String, Integer> entry : byUse) {
                HexColour colour = HexColour.parse(entry.getKey()).orElseThrow();
                nearWhite |= colour.nearWhite();
                if (inks.stream().noneMatch(ink -> ink.distance(colour) <= RasterAnalysis.TOLERANCE)) {
                    inks.add(colour);
                }
            }
            ImageTone tone = gradient ? ImageTone.CONTINUOUS
                    : raster || unknownColour ? ImageTone.UNSURE : ImageTone.FLAT;
            List<String> listed = inks.stream().limit(ImageAnalysis.MAX_COLOURS_LISTED).map(HexColour::hex).toList();
            return new ImageAnalysis(Format.SVG, ImageAnalysis.Outcome.ANALYSED, UnsureReason.NONE, 0, 0,
                    inks.size(), listed, tone, true, nearWhite);
        }
    }

    /** A CSS colour this reader names: hex, {@code rgb()}/{@code rgba()}, or a common keyword. Fully clear is none. */
    static Optional<HexColour> colour(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("#")) {
            if (v.length() == 9) {
                return "00".equals(v.substring(7)) ? Optional.empty() : HexColour.parse(v.substring(0, 7));
            }
            if (v.length() == 5) {
                return v.charAt(4) == '0' ? Optional.empty() : HexColour.parse(v.substring(0, 4));
            }
            return HexColour.parse(v);
        }
        Matcher m = RGB_FUNCTION.matcher(v);
        if (m.matches()) {
            try {
                if (m.group(4) != null && channel(m.group(4), 1) == 0) {
                    return Optional.empty();
                }
                return Optional.of(new HexColour((int) Math.round(channel(m.group(1), 255)),
                        (int) Math.round(channel(m.group(2), 255)), (int) Math.round(channel(m.group(3), 255))));
            } catch (NumberFormatException malformed) {
                return Optional.empty();
            }
        }
        Integer named = NAMED.get(v);
        return named == null ? Optional.empty() : Optional.of(HexColour.ofRgb(named));
    }

    private static double channel(String value, double full) {
        double number = value.endsWith("%")
                ? Double.parseDouble(value.substring(0, value.length() - 1)) / 100.0 * full
                : Double.parseDouble(value);
        return Math.max(0, Math.min(full, number));
    }
}
