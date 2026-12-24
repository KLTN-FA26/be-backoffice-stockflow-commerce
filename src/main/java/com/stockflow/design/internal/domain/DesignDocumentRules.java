package com.stockflow.design.internal.domain;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a design's layout must be before it is saved (kltn-docs 12 §4.2, BR-04; the storefront's
 * {@code designDocumentSchema}): a document of a known schema version, drawn on this design's template and SKU, with
 * surfaces only for the template's print areas, at most {@value #MAX_ELEMENTS_PER_SURFACE} elements on each, every
 * element identified and typed, and every image one uploaded into this design.
 *
 * <h2>Two schema versions (design-3d-print plan §4.4, §10.1 V5, V9; data design c10)</h2>
 * <ul>
 *   <li>{@value #V1}: no print choice. The layout of the studio before print methods, kept readable: the draft's
 *       {@code print_method_code} / {@code print_layout} are null, and such a draft drawn on a template is refused at
 *       submission until the customer chooses a print method (the studio then saves it as version 2).</li>
 *   <li>{@value #V2}: a {@code print} block is required - the method, the layout, {@code underbase} and the ink list,
 *       each ink a distinct {@code #RRGGBB} - and every colour the layout sets (a text and its outline, a drawn stroke,
 *       a background colour or a pattern's two colours) is one of those inks; each image element declares the inks it
 *       uses ({@code inks}, each one of the list) and its {@code tone}. The ink list is the source of the colour
 *       count, so the browser and the server count the same entries (V5); what the browser says of an image is
 *       measured again at submission ({@link LayoutInks}).</li>
 * </ul>
 *
 * <p>A {@code shape} element and a pattern background with a {@code drawing} are painted from the document's own
 * {@code library} ({@link DocumentLibrary}, kltn-docs 12 §4.13): in either version, hidden or not, the drawing must be
 * there and take as many colours as are given. A pattern of the studio before the library names a {@code patternId}
 * instead and is still accepted; that studio may be open while the server is newer.</p>
 *
 * <p>Texts a template placed together name the same {@code groupId} (kltn-docs 12 BR-28). It only says what the studio
 * moves together: each text is checked and printed on its own.</p>
 *
 * <p>Shallow otherwise, on purpose. The studio validates the full shape as it edits; what the server must know here is
 * that the layout belongs to this design, names nothing it does not own, and states its colours in one list. Whether
 * the layout can be printed - resolution, frames, the colour limit, fonts - is preflight's question, asked when the
 * customer submits it (BR-05), not on every save (BR-11 lets a draft be saved freely). A hidden element prints nothing,
 * so its colours need not be inks.</p>
 *
 * <p>Works on the plain values {@code CanonicalJson.parse} returns: maps, lists, strings, numbers, booleans.</p>
 */
public final class DesignDocumentRules {

    /** The layout version before print methods: no {@code print} block. */
    public static final int V1 = 1;

    /** The layout version with a print choice and an ink list (design-3d-print plan §4.4). */
    public static final int V2 = 2;

    /** As the studio caps it ({@code MAX_ELEMENTS_PER_SURFACE}). */
    public static final int MAX_ELEMENTS_PER_SURFACE = 200;

    /** More entries than any method prints (12 at most), room left for white and spot entries; no more. */
    public static final int MAX_INKS = 32;

    /** The longest name of an ink. */
    public static final int MAX_INK_NAME = 100;

    /** The longest reference of an ink (a Pantone code, say). */
    public static final int MAX_INK_REF = 50;

    /** The longest id of a text group. */
    static final int MAX_GROUP_ID = 64;

    private static final Set<String> ELEMENT_TYPES = Set.of("image", "text", "drawing", "shape");

    /** How wide a library background's tile is, millimetres. */
    private static final double MIN_TILE_MM = 15;
    private static final double MAX_TILE_MM = 120;

    /** The print layouts a method is offered in ({@code ck_design_draft_print_choice}). */
    public static final Set<String> PRINT_LAYOUTS = Set.of("ONE_SIDE", "TWO_SIDES", "FULL_WRAP");

    /** The three words of an image element's {@code tone}. */
    public static final Set<String> TONES = Set.of("flat", "continuous", "unsure");

    private static final String HEX = "#[0-9A-Fa-f]{6}";

    private DesignDocumentRules() {
    }

    /**
     * What a layout is checked against.
     *
     * @param templateCode the design's template
     * @param sku          the SKU the template hangs off
     * @param areaCodes    the template's print areas, in display order
     * @param assetIds     the images uploaded into this design
     */
    public record Frame(String templateCode, String sku, List<String> areaCodes, Set<String> assetIds) {
        public Frame {
            areaCodes = List.copyOf(areaCodes);
            assetIds = Set.copyOf(assetIds);
        }
    }

    /**
     * The layout a design starts with: one empty surface per print area, as the studio's {@code emptyDocument} - of
     * version {@value #V1} while no print method is chosen, else of version {@value #V2} with the choice, no underbase
     * and no inks.
     */
    public static Map<String, Object> empty(Frame frame, PrintChoice choice) {
        Map<String, Object> surfaces = new LinkedHashMap<>();
        for (String code : frame.areaCodes()) {
            surfaces.put(code, Map.of("background", Map.of("kind", "none"), "elements", List.of()));
        }
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schemaVersion", choice == null ? V1 : V2);
        document.put("templateCode", frame.templateCode());
        document.put("sku", frame.sku());
        if (choice != null) {
            document.put("print", Map.of("methodCode", choice.methodCode(), "layout", choice.layout(),
                    "underbase", false, "inks", List.of()));
        }
        document.put("surfaces", surfaces);
        return document;
    }

    /** {@link #empty(Frame, PrintChoice)} with no print method chosen. */
    public static Map<String, Object> empty(Frame frame) {
        return empty(frame, null);
    }

    /** The print method and layout a layout's {@code print} block chose (design-3d-print plan §4.4). */
    public record PrintChoice(String methodCode, String layout) {
    }

    /**
     * The print choice of {@code document}, or null for a layout of version {@value #V1}. The one place a design's
     * {@code print_method_code} / {@code print_layout} are derived from its layout, on every path that writes a layout
     * (start, save, revision from a snapshot, clone): {@code tg_design_draft_print_block} refuses a draft whose columns
     * differ from its layout's block. Assumes a document {@link #problem} accepted.
     */
    public static PrintChoice printChoice(Object document) {
        PrintBlock block = printBlock(document);
        return block == null ? null : new PrintChoice(block.methodCode(), block.layout());
    }

    /**
     * {@code document} without its print choice: version {@value #V1}, no {@code print} block, every other member as
     * it was. What a clone keeps of a layout whose print method the target variant does not offer (plan §10.1 V9): the
     * customer chooses a method there again.
     */
    public static Map<String, Object> withoutPrintChoice(Map<?, ?> document) {
        Map<String, Object> copy = new LinkedHashMap<>();
        document.forEach((key, value) -> copy.put((String) key, value));
        copy.remove("print");
        copy.put("schemaVersion", V1);
        return copy;
    }

    /**
     * {@code document} printed with {@code choice} instead (design-3d-print plan §11.3: the customer takes a suggested
     * method with one click): version {@value #V2}, its {@code print} block naming the new method and layout and keeping
     * its underbase and inks - a layout of version {@value #V1} gets a block with no underbase and no inks - and every
     * other member as it was. The files rendered from the old layout no longer name it: the studio renders them again.
     */
    public static Map<String, Object> withPrintChoice(Map<?, ?> document, PrintChoice choice) {
        Map<String, Object> copy = new LinkedHashMap<>();
        document.forEach((key, value) -> copy.put((String) key, value));
        Map<String, Object> print = new LinkedHashMap<>();
        if (document.get("print") instanceof Map<?, ?> old) {
            old.forEach((key, value) -> print.put((String) key, value));
        } else {
            print.put("underbase", false);
            print.put("inks", List.of());
        }
        print.put("methodCode", choice.methodCode());
        print.put("layout", choice.layout());
        copy.put("schemaVersion", V2);
        copy.put("print", print);
        return copy;
    }

    /**
     * One ink of a layout's list (plan §4.2 "Màu in"): its colour, what the customer calls it, the reference they want
     * matched, and whether it is white, a spot colour (meaningful on a process method) or a special ink (metallic,
     * fluorescent).
     */
    public record Ink(String hex, String name, String ref, boolean white, boolean spot, boolean special) {
    }

    /** A layout's {@code print} block, inks in the order listed, each hex upper-case. */
    public record PrintBlock(String methodCode, String layout, boolean underbase, List<Ink> inks) {
        public PrintBlock {
            inks = List.copyOf(inks);
        }

        /** Whether {@code hex} is one of the inks, whatever its case. */
        public boolean hasInk(String hex) {
            String wanted = hex.toUpperCase(Locale.ROOT);
            return inks.stream().anyMatch(ink -> ink.hex().equals(wanted));
        }
    }

    /** The {@code print} block of a version {@value #V2} layout, or null for one of version {@value #V1}. */
    public static PrintBlock printBlock(Object document) {
        if (!(document instanceof Map<?, ?> root) || !(root.get("print") instanceof Map<?, ?> print)) {
            return null;
        }
        List<Ink> inks = new ArrayList<>();
        if (print.get("inks") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> ink && ink.get("hex") instanceof String hex) {
                    inks.add(new Ink(hex.toUpperCase(Locale.ROOT), text(ink.get("name")), text(ink.get("ref")),
                            Boolean.TRUE.equals(ink.get("white")), Boolean.TRUE.equals(ink.get("spot")),
                            Boolean.TRUE.equals(ink.get("special"))));
                }
            }
        }
        return new PrintBlock((String) print.get("methodCode"), (String) print.get("layout"),
                Boolean.TRUE.equals(print.get("underbase")), inks);
    }

    /** Why {@code document} may not be saved for the design {@code frame} describes, or null when it may. */
    public static String problem(Object document, Frame frame) {
        if (!(document instanceof Map<?, ?> root)) {
            return "The document must be a JSON object";
        }
        if (!(root.get("schemaVersion") instanceof Number version)
                || (version.doubleValue() != V1 && version.doubleValue() != V2)) {
            return "schemaVersion must be " + V1 + " or " + V2;
        }
        boolean v2 = version.doubleValue() == V2;
        if (!frame.templateCode().equals(root.get("templateCode")) || !frame.sku().equals(root.get("sku"))) {
            return "The document is not drawn on this design's template";
        }
        if (!(root.get("surfaces") instanceof Map<?, ?> surfaces)) {
            return "surfaces must be an object";
        }
        if (!v2 && root.containsKey("print")) {
            return "A layout of schemaVersion 1 has no print block: save it as schemaVersion 2";
        }
        if (v2) {
            String print = printProblem(root.get("print"));
            if (print != null) {
                return print;
            }
        }
        PrintBlock inks = v2 ? printBlock(root) : null;
        DocumentLibrary library = DocumentLibrary.of(root.get("library"));
        if (library.problem() != null) {
            return library.problem();
        }
        for (Map.Entry<?, ?> surface : surfaces.entrySet()) {
            String code = (String) surface.getKey();
            if (!frame.areaCodes().contains(code)) {
                return "Surface " + shown(code) + " is not a print area of the template";
            }
            String trouble = surfaceProblem(code, surface.getValue(), frame, inks, library);
            if (trouble != null) {
                return trouble;
            }
        }
        return null;
    }

    /**
     * The {@code print} block of a version {@value #V2} layout: a method code, one of {@link #PRINT_LAYOUTS},
     * {@code underbase} true or false, and a list of at most {@value #MAX_INKS} inks, each with a distinct
     * {@code #RRGGBB} hex (case does not make two inks), an optional name and reference, and optional {@code white},
     * {@code spot} and {@code special} flags. Whether the method is offered for the template is the submission's
     * question, not the save's.
     */
    private static String printProblem(Object print) {
        if (!(print instanceof Map<?, ?> block)) {
            return "A layout of schemaVersion 2 needs a print block";
        }
        if (!(block.get("methodCode") instanceof String code) || !code.matches("[A-Z][A-Z0-9_]{0,31}")) {
            return "print.methodCode must name a print method";
        }
        if (!(block.get("layout") instanceof String layout) || !PRINT_LAYOUTS.contains(layout)) {
            return "print.layout must be one of ONE_SIDE, TWO_SIDES, FULL_WRAP";
        }
        if (!(block.get("underbase") instanceof Boolean)) {
            return "print.underbase must be true or false";
        }
        if (!(block.get("inks") instanceof List<?> list)) {
            return "print.inks must be an array";
        }
        if (list.size() > MAX_INKS) {
            return "print.inks lists more than " + MAX_INKS + " inks";
        }
        Set<String> seen = new HashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> ink) || !(ink.get("hex") instanceof String hex) || !hex.matches(HEX)) {
                return "Every ink in print.inks needs a #RRGGBB hex";
            }
            if (!seen.add(hex.toUpperCase(Locale.ROOT))) {
                return "Ink " + hex + " is listed twice in print.inks";
            }
            if (!optionalText(ink.get("name"), MAX_INK_NAME) || !optionalText(ink.get("ref"), MAX_INK_REF)) {
                return "Ink " + hex + ": a name is at most " + MAX_INK_NAME + " characters, a reference at most "
                        + MAX_INK_REF;
            }
            for (String flag : List.of("white", "spot", "special")) {
                if (ink.get(flag) != null && !(ink.get(flag) instanceof Boolean)) {
                    return "Ink " + hex + ": " + flag + " must be true or false";
                }
            }
        }
        return null;
    }

    private static String surfaceProblem(String code, Object surface, Frame frame, PrintBlock inks,
                                         DocumentLibrary library) {
        if (!(surface instanceof Map<?, ?> content) || !(content.get("elements") instanceof List<?> elements)) {
            return "Surface " + code + " needs an elements array";
        }
        if (!(content.get("background") instanceof Map<?, ?> background)) {
            return "Surface " + code + " needs a background";
        }
        if (elements.size() > MAX_ELEMENTS_PER_SURFACE) {
            return "Surface " + code + " has more than " + MAX_ELEMENTS_PER_SURFACE + " elements";
        }
        if ("pattern".equals(background.get("kind")) && background.containsKey("drawing")) {
            String what = "The background of surface " + code;
            String drawn = drawingProblem(what, background, library);
            if (drawn != null) {
                return drawn;
            }
            if (!(background.get("scale") instanceof Number tile) || !(tile.doubleValue() >= MIN_TILE_MM)
                    || !(tile.doubleValue() <= MAX_TILE_MM)) {
                return what + ": scale is " + (int) MIN_TILE_MM + " to " + (int) MAX_TILE_MM + " mm";
            }
        }
        if (inks != null) {
            String colours = backgroundColourProblem(code, background, inks);
            if (colours != null) {
                return colours;
            }
        }
        Set<String> ids = new HashSet<>();
        for (Object item : elements) {
            if (!(item instanceof Map<?, ?> element) || !(element.get("id") instanceof String id) || id.isEmpty()) {
                return "Every element of surface " + code + " needs an id";
            }
            if (!ids.add(id)) {
                return "Element id " + shown(id) + " is used twice on surface " + code;
            }
            if (!(element.get("type") instanceof String type) || !ELEMENT_TYPES.contains(type)) {
                return "Element " + shown(id) + " has no known type";
            }
            if (!optionalText(element.get("groupId"), MAX_GROUP_ID) || "".equals(element.get("groupId"))) {
                return "Element " + shown(id) + ": groupId is 1 to " + MAX_GROUP_ID + " characters";
            }
            if (type.equals("image") && !(element.get("assetId") instanceof String asset
                    && frame.assetIds().contains(asset))) {
                return "Element " + shown(id) + " shows an image that is not uploaded into this design";
            }
            if (type.equals("shape")) {
                String drawn = shapeProblem("Element " + shown(id), element, library);
                if (drawn != null) {
                    return drawn;
                }
            }
            if (inks != null) {
                String colours = elementColourProblem(id, type, element, inks);
                if (colours != null) {
                    return colours;
                }
            }
        }
        return null;
    }

    /** What names a {@code drawing} and colours it: the drawing is in the library and takes that many colours. */
    private static String drawingProblem(String what, Map<?, ?> owner, DocumentLibrary library) {
        DocumentLibrary.Drawing drawing = owner.get("drawing") instanceof String key ? library.drawings().get(key)
                : null;
        if (drawing == null) {
            return what + " uses a drawing that is not in the document's library";
        }
        if (!(owner.get("colors") instanceof List<?> colours) || colours.size() != drawing.slots()) {
            return what + " needs " + drawing.slots() + " colors, one for each slot of its drawing";
        }
        return null;
    }

    /** A library element, and the plain shape behind it when it has one. */
    private static String shapeProblem(String what, Map<?, ?> element, DocumentLibrary library) {
        String drawn = drawingProblem(what, element, library);
        if (drawn != null) {
            return drawn;
        }
        if (!library.drawings().get((String) element.get("drawing")).inFrame()) {
            // Its frame is what is checked against the print area; ink outside it would escape that check.
            return what + " uses a drawing that leaves its frame";
        }
        if (element.get("base") != null && !(element.get("base") instanceof Map<?, ?> base
                && base.get("shape") instanceof String shape && LibraryBase.SHAPES.contains(shape))) {
            return what + ": base.shape must be one of circle, ellipse, square, rounded, hexagon, seal";
        }
        return null;
    }

    /** A background's colour, or each of a pattern's, one of the inks. */
    private static String backgroundColourProblem(String code, Map<?, ?> background, PrintBlock inks) {
        Object kind = background.get("kind");
        List<Object> colours = new ArrayList<>();
        if ("color".equals(kind)) {
            colours.add(background.get("color"));
        } else if ("pattern".equals(kind)) {
            if (!(background.get("colors") instanceof List<?> two) || two.isEmpty()) {
                return "The pattern background of surface " + code + " needs its colors";
            }
            colours.addAll(two);
        }
        for (Object colour : colours) {
            String problem = inkProblem(colour, inks, "The background of surface " + code);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    /**
     * The colours an element sets, each one of the inks: a text's colour and its outline's, a drawn stroke's (an erase
     * stroke prints nothing), a library shape's and its base's. An image declares its tone and the inks it uses, each one of the list.
     */
    private static String elementColourProblem(String id, String type, Map<?, ?> element, PrintBlock inks) {
        String what = "Element " + shown(id);
        if (type.equals("image")) {
            if (!(element.get("tone") instanceof String tone) || !TONES.contains(tone)) {
                return what + ": tone must be one of flat, continuous, unsure";
            }
            if (!(element.get("inks") instanceof List<?> declared)) {
                return what + ": inks must be an array of the print.inks it uses";
            }
            if (Boolean.TRUE.equals(element.get("hidden"))) {
                return null;
            }
            for (Object hex : declared) {
                String problem = inkProblem(hex, inks, what);
                if (problem != null) {
                    return problem;
                }
            }
            return null;
        }
        if (Boolean.TRUE.equals(element.get("hidden"))) {
            return null;
        }
        if (type.equals("text")) {
            String problem = inkProblem(element.get("color"), inks, what);
            if (problem == null && element.get("outline") instanceof Map<?, ?> outline) {
                problem = inkProblem(outline.get("color"), inks, what + "'s outline");
            }
            return problem;
        }
        if (type.equals("shape")) {
            for (Object hex : (List<?>) element.get("colors")) {
                String problem = inkProblem(hex, inks, what);
                if (problem != null) {
                    return problem;
                }
            }
            return element.get("base") instanceof Map<?, ?> base
                    ? inkProblem(base.get("color"), inks, what + "'s base") : null;
        }
        if (element.get("strokes") instanceof List<?> strokes) {
            for (Object item : strokes) {
                if (item instanceof Map<?, ?> stroke && !"erase".equals(stroke.get("mode"))) {
                    String problem = inkProblem(stroke.get("color"), inks, what);
                    if (problem != null) {
                        return problem;
                    }
                }
            }
        }
        return null;
    }

    private static String inkProblem(Object colour, PrintBlock inks, String what) {
        if (!(colour instanceof String hex) || !hex.matches(HEX)) {
            return what + " needs a #RRGGBB colour";
        }
        if (!inks.hasInk(hex)) {
            return what + " uses " + hex + ", which is not one of print.inks";
        }
        return null;
    }

    private static boolean optionalText(Object value, int max) {
        return value == null || value instanceof String text && text.length() <= max;
    }

    private static String text(Object value) {
        return value instanceof String text ? text : null;
    }

    /** A client's string in a message, cut short: a hostile name may be most of a megabyte. */
    private static String shown(String text) {
        if (text.length() <= 40) {
            return "'" + text + "'";
        }
        int end = Character.isHighSurrogate(text.charAt(39)) ? 39 : 40;
        return "'" + text.substring(0, end) + "...'";
    }
}
