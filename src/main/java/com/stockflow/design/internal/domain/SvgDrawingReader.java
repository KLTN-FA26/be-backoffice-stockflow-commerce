package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.DrawingProblem.Code;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Reads an uploaded SVG into a {@link LibraryDrawing} (kltn-docs 12 §4.13 step 44), or says why it cannot be one.
 *
 * <p>What the studio and the print file paint is filled outlines in flat colours, so anything else the file would show -
 * a stroke, a gradient, a picture, text, a mask, see-through paint - is refused by name instead of being dropped: a
 * library drawing must look like the file its author sent. What paints nothing ({@code fill="none"}, hidden layers,
 * metadata, a clip that cuts nothing) is ignored, because drawing programs write plenty of it.</p>
 *
 * <p>The input is an uploader's. Every loop is bounded by the file's size, nesting by {@value #MAX_DEPTH}, and any
 * failure ends as a problem, never as an exception.</p>
 */
public final class SvgDrawingReader {

    private static final int MAX_ELEMENTS = 50_000;
    private static final int MAX_DEPTH = 200;
    private static final int MAX_PROBLEMS = 10;
    private static final int MAX_VALUE_LENGTH = 200;
    /** Side of the picture that measures how much of each colour shows. */
    private static final int SAMPLE = 128;
    private static final String SVG_NAMESPACE = "http://www.w3.org/2000/svg";

    private static final Set<String> CONTAINERS = Set.of("svg", "g", "a", "switch");
    private static final Set<String> SHAPES = Set.of("path", "rect", "circle", "ellipse", "polygon", "polyline", "line");
    private static final Map<String, Double> UNITS = Map.of("", 1.0, "px", 1.0, "pt", 96 / 72.0, "pc", 16.0,
            "mm", 96 / 25.4, "cm", 96 / 2.54, "in", 96.0);

    /**
     * @param drawing  null when {@code problems} is not empty
     * @param problems each code once, in the order met
     */
    public record Reading(LibraryDrawing drawing, List<DrawingProblem> problems) {
    }

    /** What an element hands to its children. */
    private record Inherited(AffineTransform at, String fill, String stroke, String strokeWidth, String fillOpacity,
                             String rule, boolean hidden) {
    }

    private record Painted(Path2D path, String rule, String hex) {
    }

    private final LibraryKind kind;
    private final Map<Code, DrawingProblem> problems = new LinkedHashMap<>();
    private final List<Painted> painted = new ArrayList<>();
    private final Map<String, Element> byId = new HashMap<>();
    private SvgStyles styles;
    private double width;
    private double height;
    private int elements;

    private SvgDrawingReader(LibraryKind kind) {
        this.kind = kind;
    }

    /** Reads any bytes at all: what cannot be a drawing comes back as problems. */
    public static Reading read(byte[] svg, LibraryKind kind) {
        SvgDrawingReader reader = new SvgDrawingReader(kind);
        LibraryDrawing drawing = null;
        try {
            drawing = reader.readDocument(svg);
        } catch (TooComplexException | StackOverflowError tooMuch) {
            reader.problem(Code.TOO_COMPLEX);
        } catch (Exception unreadable) {
            reader.problem(Code.NOT_SVG);
        }
        List<DrawingProblem> found = reader.problems.values().stream().limit(MAX_PROBLEMS).toList();
        return new Reading(found.isEmpty() ? drawing : null, found);
    }

    private static final class TooComplexException extends RuntimeException {
        TooComplexException() {
            super("Too many elements, or nested too deep", null, false, false);
        }
    }

    private LibraryDrawing readDocument(byte[] svg) throws Exception {
        Document document = SvgDocuments.parser().parse(new ByteArrayInputStream(svg));
        Element root = document.getDocumentElement();
        if (root == null || !"svg".equals(SvgDocuments.local(root))) {
            problem(Code.NOT_SVG);
            return null;
        }
        double[] origin = frame(root);
        if (origin == null) {
            problem(Code.NO_SIZE);
            return null;
        }
        index(root, 0);
        styles = new SvgStyles(document);
        if (styles.unreadRule()) {
            problem(Code.UNKNOWN_COLOUR);
        }
        visit(root, new Inherited(AffineTransform.getTranslateInstance(-origin[0], -origin[1]), "#000000", "none", "1",
                "1", "nonzero", false), true);
        if (!problems.isEmpty()) {
            return null;
        }
        try {
            return drawing();
        } catch (IllegalArgumentException outOfRange) {
            problem(Code.BAD_PATH);
            return null;
        }
    }

    /** Sets the frame's size from {@code viewBox}, or from {@code width} and {@code height}; its origin, or null. */
    private double[] frame(Element root) {
        double[] origin = {0, 0};
        String viewBox = root.getAttribute("viewBox").trim();
        try {
            if (!viewBox.isEmpty()) {
                double[] box = numbers(viewBox);
                if (box.length != 4) {
                    return null;
                }
                origin = new double[] {box[0], box[1]};
                width = box[2];
                height = box[3];
            } else {
                width = length(root.getAttribute("width"), Double.NaN);
                height = length(root.getAttribute("height"), Double.NaN);
            }
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        return width > 0 && height > 0 ? origin : null;
    }

    private void index(Element element, int depth) {
        if (++elements > MAX_ELEMENTS || depth > MAX_DEPTH) {
            throw new TooComplexException();
        }
        if (element.hasAttribute("id")) {
            byId.putIfAbsent(element.getAttribute("id"), element);
        }
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element childElement) {
                index(childElement, depth + 1);
            }
        }
    }

    private void visit(Element element, Inherited parent, boolean root) {
        String namespace = element.getNamespaceURI();
        if (namespace != null && !SVG_NAMESPACE.equals(namespace)) {
            return;
        }
        String name = SvgDocuments.local(element);
        boolean container = CONTAINERS.contains(name);
        boolean shape = SHAPES.contains(name);
        Code refused = switch (name) {
            case "text", "tspan", "textpath", "flowroot" -> Code.TEXT;
            // Illustrator keeps its own data in a foreignObject no browser is asked to show.
            case "foreignobject" -> element.hasAttribute("requiredExtensions") ? null : Code.TEXT;
            case "image" -> Code.IMAGE;
            case "use" -> Code.USE;
            // A nested svg cuts its content at a viewport of its own.
            case "svg" -> root ? null : Code.CLIP;
            default -> null;
        };
        if (!container && !shape && refused == null) {
            return;
        }
        Map<String, String> css = styles.of(element);
        if ("none".equals(css.get("display"))) {
            return;
        }
        if (refused != null) {
            problem(refused);
            return;
        }
        if (isSet(css.get("mask"))) {
            problem(Code.MASK);
        }
        if (isSet(css.get("filter"))) {
            problem(Code.FILTER);
        }
        if (seeThrough(css.get("opacity"))
                || css.containsKey("mix-blend-mode") && !"normal".equalsIgnoreCase(css.get("mix-blend-mode"))) {
            problem(Code.OPACITY);
        }
        Inherited own = new Inherited(placed(parent.at(), css), own(css, "fill", parent.fill()),
                own(css, "stroke", parent.stroke()), own(css, "stroke-width", parent.strokeWidth()),
                own(css, "fill-opacity", parent.fillOpacity()), own(css, "fill-rule", parent.rule()),
                css.containsKey("visibility") && !"inherit".equals(css.get("visibility"))
                        ? !"visible".equals(css.get("visibility")) : parent.hidden());
        int before = painted.size();
        if (shape) {
            shape(name, element, own);
        } else {
            for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element childElement) {
                    visit(childElement, own, false);
                }
            }
        }
        if (isSet(css.get("clip-path"))) {
            clip(css.get("clip-path"), own.at(), painted.subList(before, painted.size()));
        }
    }

    private static String own(Map<String, String> css, String property, String inherited) {
        String value = css.get(property);
        return value == null || value.isEmpty() || value.equalsIgnoreCase("inherit") ? inherited : value;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isEmpty() && !value.equalsIgnoreCase("none");
    }

    private void shape(String name, Element element, Inherited style) {
        if (style.hidden()) {
            return;
        }
        if (isSet(style.stroke()) && !"transparent".equalsIgnoreCase(style.stroke()) && !zero(style.strokeWidth())) {
            problem(Code.STROKE);
        }
        String hex = "line".equals(name) ? null : colour(style.fill());
        if (hex == null) {
            return;
        }
        if (seeThrough(style.fillOpacity())) {
            problem(Code.OPACITY);
        }
        try {
            Path2D path = outline(name, element);
            path.transform(style.at());
            Rectangle2D box = path.getBounds2D();
            // Filled, an outline with no area paints nothing; a coordinate past a double's range is no outline.
            if (!Double.isFinite(box.getMinX() + box.getMinY() + box.getMaxX() + box.getMaxY())) {
                problem(Code.BAD_PATH);
            } else if (box.getWidth() > 0 && box.getHeight() > 0
                    && (kind == LibraryKind.ELEMENT || box.intersects(0, 0, width, height))) {
                painted.add(new Painted(path, "evenodd".equalsIgnoreCase(style.rule()) ? "evenodd" : "nonzero", hex));
            }
        } catch (SvgPathReader.TooLongException tooLong) {
            problem(Code.TOO_COMPLEX);
        } catch (IllegalArgumentException malformed) {
            problem(Code.BAD_PATH);
        }
    }

    private Path2D outline(String name, Element e) {
        double diagonal = Math.hypot(width, height) / Math.sqrt(2);
        return switch (name) {
            case "path" -> SvgPathReader.read(e.getAttribute("d"));
            case "polygon", "polyline" -> {
                String points = e.getAttribute("points").trim();
                yield points.isEmpty() ? new Path2D.Double() : SvgPathReader.read("M" + points);
            }
            case "circle" -> {
                double r = length(e.getAttribute("r"), diagonal);
                yield ellipse(length(e.getAttribute("cx"), width), length(e.getAttribute("cy"), height), r, r);
            }
            case "ellipse" -> ellipse(length(e.getAttribute("cx"), width), length(e.getAttribute("cy"), height),
                    length(e.getAttribute("rx"), width), length(e.getAttribute("ry"), height));
            default -> {
                double w = length(e.getAttribute("width"), width);
                double h = length(e.getAttribute("height"), height);
                double rx = length(e.getAttribute(e.hasAttribute("rx") ? "rx" : "ry"), width);
                double ry = length(e.getAttribute(e.hasAttribute("ry") ? "ry" : "rx"), height);
                double x = length(e.getAttribute("x"), width);
                double y = length(e.getAttribute("y"), height);
                yield new Path2D.Double(rx > 0 && ry > 0
                        ? new RoundRectangle2D.Double(x, y, w, h, Math.min(2 * rx, w), Math.min(2 * ry, h))
                        : new Rectangle2D.Double(x, y, w, h));
            }
        };
    }

    private static Path2D ellipse(double cx, double cy, double rx, double ry) {
        return new Path2D.Double(new Ellipse2D.Double(cx - rx, cy - ry, 2 * rx, 2 * ry));
    }

    /**
     * A clip is accepted when it changes nothing: one plain rectangle, upright, round all it clips - or round the whole
     * tile of a background, which is cut there anyway. Figma wraps every export in one.
     */
    private void clip(String value, AffineTransform at, List<Painted> clipped) {
        if (clipped.isEmpty()) {
            return;
        }
        Element clip = byId.get(reference(value));
        Rectangle2D hole = null;
        if (clip != null && "clippath".equals(SvgDocuments.local(clip))
                && !"objectBoundingBox".equals(clip.getAttribute("clipPathUnits"))) {
            List<Element> inside = new ArrayList<>();
            for (Node child = clip.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element childElement) {
                    inside.add(childElement);
                }
            }
            if (inside.size() == 1 && "rect".equals(SvgDocuments.local(inside.get(0)))
                    && !inside.get(0).hasAttribute("rx") && !inside.get(0).hasAttribute("ry")) {
                AffineTransform place = placed(placed(at, styles.of(clip)), styles.of(inside.get(0)));
                if (place.getShearX() == 0 && place.getShearY() == 0) {
                    try {
                        hole = place.createTransformedShape(outline("rect", inside.get(0))).getBounds2D();
                    } catch (IllegalArgumentException malformed) {
                        hole = null;
                    }
                }
            }
        }
        if (hole != null) {
            double slack = Math.max(width, height) / 200;
            Rectangle2D content = kind == LibraryKind.BACKGROUND ? new Rectangle2D.Double(0, 0, width, height)
                    : bounds(clipped);
            if (new Rectangle2D.Double(hole.getX() - slack, hole.getY() - slack, hole.getWidth() + 2 * slack,
                    hole.getHeight() + 2 * slack).contains(content)) {
                return;
            }
        }
        problem(Code.CLIP);
    }

    private static Rectangle2D bounds(List<Painted> shapes) {
        Rectangle2D all = null;
        for (Painted shape : shapes) {
            Rectangle2D box = shape.path().getBounds2D();
            all = all == null ? box : all.createUnion(box);
        }
        return all;
    }

    /** {@code #RRGGBB}, or null when nothing is painted or the paint is refused. */
    private String colour(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || v.equals("none") || v.equals("transparent")) {
            return null;
        }
        if (v.startsWith("url(")) {
            Element target = byId.get(reference(value));
            problem(target != null && "pattern".equals(SvgDocuments.local(target)) ? Code.PATTERN : Code.GRADIENT);
            return null;
        }
        double alpha = SvgColours.alpha(v);
        if (alpha == 0) {
            return null;
        }
        HexColour colour = SvgColours.colour(v).orElse(null);
        if (colour == null) {
            problem(Code.UNKNOWN_COLOUR);
            return null;
        }
        if (alpha < 1) {
            problem(Code.OPACITY);
        }
        return colour.hex();
    }

    /** The id in {@code url(#id)}, quoted or not. */
    private static String reference(String value) {
        int from = value.indexOf('#');
        int to = value.indexOf(')', Math.max(from, 0));
        return from < 0 || to < 0 ? "" : value.substring(from + 1, to).replace("\"", "").replace("'", "").trim();
    }

    private static boolean seeThrough(String opacity) {
        if (opacity == null || opacity.isEmpty()) {
            return false;
        }
        try {
            boolean percent = opacity.endsWith("%");
            double value = number(percent ? opacity.substring(0, opacity.length() - 1) : opacity);
            return value < (percent ? 100 : 1);
        } catch (IllegalArgumentException unreadable) {
            // Invalid, so a browser ignores it.
            return false;
        }
    }

    private static boolean zero(String width) {
        try {
            return length(width, 0) == 0;
        } catch (IllegalArgumentException unreadable) {
            return false;
        }
    }

    private AffineTransform placed(AffineTransform parent, Map<String, String> css) {
        String value = css.get("transform");
        if (!isSet(value)) {
            return parent;
        }
        AffineTransform at = new AffineTransform(parent);
        try {
            if (css.containsKey("transform-origin")) {
                throw new IllegalArgumentException("transform-origin is not read");
            }
            int from = 0;
            while (from < value.length()) {
                int open = value.indexOf('(', from);
                int close = open < 0 ? -1 : value.indexOf(')', open);
                if (close < 0) {
                    throw new IllegalArgumentException("Not a transform");
                }
                double[] p = numbers(value.substring(open + 1, close));
                at.concatenate(transform(value.substring(from, open).replace(',', ' ').trim(), p));
                from = close + 1;
                while (from < value.length() && (value.charAt(from) == ',' || value.charAt(from) <= ' ')) {
                    from++;
                }
            }
        } catch (IllegalArgumentException malformed) {
            problem(Code.BAD_PATH);
        }
        return at;
    }

    private static AffineTransform transform(String name, double[] p) {
        String call = name + p.length;
        return switch (call) {
            case "matrix6" -> new AffineTransform(p);
            case "translate1" -> AffineTransform.getTranslateInstance(p[0], 0);
            case "translate2" -> AffineTransform.getTranslateInstance(p[0], p[1]);
            case "scale1" -> AffineTransform.getScaleInstance(p[0], p[0]);
            case "scale2" -> AffineTransform.getScaleInstance(p[0], p[1]);
            case "rotate1" -> AffineTransform.getRotateInstance(Math.toRadians(p[0]));
            case "rotate3" -> AffineTransform.getRotateInstance(Math.toRadians(p[0]), p[1], p[2]);
            case "skewX1" -> AffineTransform.getShearInstance(Math.tan(Math.toRadians(p[0])), 0);
            case "skewY1" -> AffineTransform.getShearInstance(0, Math.tan(Math.toRadians(p[0])));
            default -> throw new IllegalArgumentException("Not a transform");
        };
    }

    private static double[] numbers(String text) {
        if (text.length() > MAX_VALUE_LENGTH) {
            throw new IllegalArgumentException("Too long");
        }
        List<Double> numbers = new ArrayList<>();
        for (String part : text.trim().split("[\\s,]+")) {
            numbers.add(number(part));
        }
        return numbers.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private static double number(String text) {
        String t = text.trim();
        if (t.isEmpty() || t.length() > MAX_VALUE_LENGTH || !t.chars().allMatch(c -> "0123456789+-.eE".indexOf(c) >= 0)) {
            throw new IllegalArgumentException("Not a number");
        }
        double value = Double.parseDouble(t);
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Out of range");
        }
        return value;
    }

    /** A length in user units; absent is 0, a percentage is of {@code whole}. */
    private static double length(String text, double whole) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            return Double.isNaN(whole) ? Double.NaN : 0;
        }
        if (t.endsWith("%")) {
            return number(t.substring(0, t.length() - 1)) / 100 * whole;
        }
        int unit = t.length();
        while (unit > 0 && Character.isLetter(t.charAt(unit - 1))) {
            unit--;
        }
        Double factor = UNITS.get(t.substring(unit).toLowerCase(Locale.ROOT));
        if (factor == null) {
            throw new IllegalArgumentException("Unknown unit");
        }
        return number(t.substring(0, unit)) * factor;
    }

    private LibraryDrawing drawing() {
        Set<String> colours = new LinkedHashSet<>();
        painted.forEach(shape -> colours.add(shape.hex()));
        if (colours.isEmpty()) {
            problem(Code.NO_COLOUR);
            return null;
        }
        if (colours.size() > LibraryDrawing.MAX_COLOURS) {
            problems.put(Code.TOO_MANY_COLOURS, DrawingProblem.of(Code.TOO_MANY_COLOURS, "count", colours.size(),
                    "max", LibraryDrawing.MAX_COLOURS));
            return null;
        }
        Rectangle2D frame = kind == LibraryKind.ELEMENT ? bounds(painted)
                : new Rectangle2D.Double(0, 0, width, height);
        double scale = LibraryDrawing.LONG_SIDE / Math.max(frame.getWidth(), frame.getHeight());
        double w = tenths(frame.getWidth() * scale);
        double h = tenths(frame.getHeight() * scale);
        if (!(w >= 1 && h >= 1)) {
            problem(Code.NO_SIZE);
            return null;
        }
        AffineTransform fit = AffineTransform.getScaleInstance(scale, scale);
        fit.translate(-frame.getX(), -frame.getY());
        painted.forEach(shape -> shape.path().transform(fit));

        List<String> outlines = painted.stream().map(shape -> LibraryPath.write(shape.path())).toList();
        int length = outlines.stream().mapToInt(String::length).sum();
        if (length > LibraryDrawing.MAX_PATH_LENGTH) {
            problems.put(Code.TOO_COMPLEX, DrawingProblem.of(Code.TOO_COMPLEX, "length", length, "max",
                    LibraryDrawing.MAX_PATH_LENGTH));
            return null;
        }
        List<String> slots = byShownArea(List.copyOf(colours));
        List<LibraryDrawing.Shape> shapes = new ArrayList<>();
        for (int i = 0; i < painted.size(); i++) {
            shapes.add(new LibraryDrawing.Shape(slots.indexOf(painted.get(i).hex()), painted.get(i).rule(),
                    outlines.get(i)));
        }
        return new LibraryDrawing(w, h, List.copyOf(shapes), slots);
    }

    private static double tenths(double value) {
        return Math.round(value * 10) / 10.0;
    }

    /** The colours, the one that covers most of the drawing first; equal ones in paint order. */
    private List<String> byShownArea(List<String> colours) {
        BufferedImage sample = new BufferedImage(SAMPLE, SAMPLE, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sample.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
            g.scale((double) SAMPLE / LibraryDrawing.LONG_SIDE, (double) SAMPLE / LibraryDrawing.LONG_SIDE);
            for (Painted shape : painted) {
                shape.path().setWindingRule("evenodd".equals(shape.rule()) ? Path2D.WIND_EVEN_ODD
                        : Path2D.WIND_NON_ZERO);
                g.setColor(new Color(colours.indexOf(shape.hex()) + 1));
                g.fill(shape.path());
            }
        } finally {
            g.dispose();
        }
        int[] shown = new int[colours.size()];
        for (int pixel : sample.getRGB(0, 0, SAMPLE, SAMPLE, null, 0, SAMPLE)) {
            int slot = (pixel & 0xFFFFFF) - 1;
            if (slot >= 0) {
                shown[slot]++;
            }
        }
        List<String> ordered = new ArrayList<>(colours);
        ordered.sort(Comparator.comparingInt(hex -> -shown[colours.indexOf(hex)]));
        return List.copyOf(ordered);
    }

    private void problem(Code code) {
        problems.putIfAbsent(code, DrawingProblem.of(code));
    }
}
