package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.typesetting.TextMetrics;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The server's preflight of a design's layout (kltn-docs 12 BR-05; Design Studio plan D6; design-3d-print plan §4.3,
 * §4.4, §10.1), run when the customer submits it and when the studio asks for a dry run. Each finding names its rule,
 * its level and, where it has one, the print area and the element, so the studio can select what is at fault.
 *
 * <h2>Levels (§4.3, §10.1 V7; decided by the plan on 2026-12-13)</h2>
 * <p>Every finding used to block - there was no warning level (decision B18). That is reversed: what the machine
 * counts for sure and the customer can fix blocks ({@link Level#BLOCK}); what it cannot be sure of lets the design go
 * with a "needs checking" flag for the coordinator ({@link Level#REVIEW}); what only advises is a note
 * ({@link Level#NOTE}). Only a BLOCK refuses a submission. A rigid rule that blocked for less than certainty would
 * either stall the customer or teach the coordinator to approve without looking; one that only noted would let a
 * design the press cannot print reach the coordinator again and again.</p>
 *
 * <h2>The rules of the template (every layout)</h2>
 * <ul>
 *   <li>{@code EMPTY_DESIGN} - no surface has a background or a visible element;</li>
 *   <li>{@code ELEMENT_INVALID} - an element the rules below cannot read (a placement, a size, a stroke missing or not
 *       a number);</li>
 *   <li>{@code OUTSIDE_PRINT_AREA} - an image or a drawing reaches past the print area - or, under a print method, past
 *       its frames and the bleed beyond them - or covers none of it, unless it covers the whole area: that is a
 *       background, cut to the area; a text whose lines (or, unmeasured, whose anchor) leave the area or the frames;</li>
 *   <li>{@code DPI_BELOW_MIN} - an image placed so large that it falls under the template's minimum resolution,
 *       counted from the pixel size the server measured, not the one the browser sent;</li>
 *   <li>{@code ASSET_INVALID} - an image that is not one of this design's, or no longer of a type or size the
 *       template takes;</li>
 *   <li>{@code FONT_NOT_ALLOWED} - text in a font the template does not allow.</li>
 * </ul>
 *
 * <h2>The rules of the print method (a layout of schema version 2, against the effective {@link PrintOption})</h2>
 * <ul>
 *   <li>the colour count and the inks ({@link PrintColours}), of the ink list and of what the server read in the images
 *       ({@link LayoutInks}): {@code COLOR_COUNT_EXCEEDED}, {@code WHITE_NOT_AVAILABLE},
 *       {@code UNDERBASE_NOT_AVAILABLE}, {@code INK_NOT_ALLOWED}, {@code SPECIAL_INK};</li>
 *   <li>{@code TONE_NOT_ALLOWED} - an image the server reads as a photo or a gradient under a method of solid inks
 *       ({@code SOLID}, {@code TINT}); {@code TRANSPARENCY_NOT_ALLOWED} - an element less than fully opaque under {@code SOLID} (V18):
 *       both BLOCK, or REVIEW under a method whose over-limit policy is {@code REVIEW};</li>
 *   <li>{@code COLOR_COUNT_UNCERTAIN} - an image the server could not read (REVIEW), or whose count is an estimate
 *       (REVIEW when the count is at the limit, else a NOTE);
 *       {@code IMAGES_NOT_ANALYSED} (REVIEW) - images past the number the server reads per submission;</li>
 *   <li>{@code WHITE_AREAS_BARE} (REVIEW) - an image with white areas under a method without white ink, on a material
 *       that is not white: the customer was told and may send it, the coordinator sees that those areas show the
 *       material, or that an all-white image prints nothing;</li>
 *   <li>{@code SURFACE_NOT_IN_LAYOUT} - a face of a bag or a box the layout does not print carries something;
 *       {@code BACKGROUND_IN_FRAMES} (BLOCK) - a background on a cup printed in frames (one or two sides): the print
 *       file is the whole band, so the background would run round the cup while the method prints only the frames
 *       (owner decision 2026-12-21: a framed layout takes no background);
 *       {@code ON_SEAM} - an element on the seam of a cup printed all round: BLOCK on a gap or a glue strip, NOTE on an
 *       overlap; {@code CROSSES_SAFE_AREA} (NOTE) - an element past a safe line ({@link PrintFrames}). A background, and
 *       an element covering the whole area, are not checked against frames or the seam (V17);</li>
 *   <li>{@code TOO_THIN} (a stroke or a text outline thinner than {@code minLineMm}) and {@code TEXT_TOO_SMALL} (text
 *       under {@code minTextPt}): NOTE; a white one on a background is reverse and is held to the reverse minimums
 *       (V19).</li>
 * </ul>
 *
 * <p>The geometry is the studio's own ({@code geometry/element.ts}, {@code preflight/rules/area.ts}), ported so that an
 * element is checked where the customer saw it. Text is laid out by the browser with its fonts; the server measures it
 * with the studio's own widths ({@link TextMetrics}), so a line that runs past the area or a frame is caught here too.
 * A text the table cannot measure (a font or a letter it does not hold) is checked at its anchor only, as before (V13).
 * Hidden elements are not printed and are not checked.</p>
 *
 * <p>Each finding carries, besides its English message, the numbers behind it ({@code values}), so the studio can word
 * it in the customer's language.</p>
 *
 * <p>Works on the plain values {@code CanonicalJson.parse} returns.</p>
 */
public final class LayoutPreflight {

    /** The cup layouts printed in frames, which take no background ({@code BACKGROUND_IN_FRAMES}). */
    private static final Set<String> FRAMED_LAYOUTS = Set.of("ONE_SIDE", "TWO_SIDES");

    /** Outline points are tested this far inside the outline, so an element laid exactly on a boundary is not "over". */
    private static final double EDGE_TOLERANCE_MM = 0.001;
    /** Segments each straight edge is cut into when sampled: even, so every edge's midpoint is tested. */
    private static final int EDGE_SEGMENTS = 10;
    /** Points sampled along each of the top and bottom edges of an element wrapped round a cup. */
    private static final int WRAP_OUTLINE_SAMPLES = 16;

    /** Share of a measured text's width the server lets pass, on top of {@link #TEXT_SLACK_MM}. */
    private static final double TEXT_SLACK_SHARE = 0.01;

    /** Millimetres of a measured text's width the server lets pass. */
    private static final double TEXT_SLACK_MM = 0.2;
    private static final double MM_PER_INCH = 25.4;

    private LayoutPreflight() {
    }

    /** How much a finding weighs (plan §4.3). */
    public enum Level {
        /** The design cannot be submitted until the customer fixes it. */
        BLOCK,
        /** The design goes, flagged: the coordinator checks exactly this ("Cần soát"). */
        REVIEW,
        /** Advice only, shown to the customer and in the dossier. */
        NOTE
    }

    /** What the server knows of an uploaded image: its stored type and size, and its measured size in pixels. */
    public record Asset(String contentType, long sizeBytes, int widthPx, int heightPx) {
    }

    /**
     * One finding. {@code surfaceCode} and {@code elementId} are null for a finding about the whole design;
     * {@code values} holds the numbers behind it, in a stable order, empty when there are none.
     */
    public record Issue(String rule, Level level, String surfaceCode, String elementId, String message,
                        Map<String, Object> values) {
        public Issue {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }

        /** A blocking finding with the numbers behind it. */
        public Issue(String rule, String surfaceCode, String elementId, String message, Map<String, Object> values) {
            this(rule, Level.BLOCK, surfaceCode, elementId, message, values);
        }

        /** A blocking finding. */
        public Issue(String rule, String surfaceCode, String elementId, String message) {
            this(rule, Level.BLOCK, surfaceCode, elementId, message, Map.of());
        }

        public boolean blocks() {
            return level == Level.BLOCK;
        }
    }

    /**
     * The images the server read for this preflight, by asset id, and how many it did not read because of the bound
     * on readings per submission.
     */
    public record ImageReadings(Map<String, ImageAnalysis> byAsset, int skipped) {
        public static final ImageReadings NONE = new ImageReadings(Map.of(), 0);

        public ImageReadings {
            byAsset = Map.copyOf(byAsset);
        }
    }

    /**
     * Every finding, and what was counted under the print method: the colours, the colours allowed and the plates (null
     * without a method, or for a layout without an ink list).
     */
    public record Result(List<Issue> issues, Integer countedColours, Integer colourLimit, Integer plates) {
        public Result {
            issues = List.copyOf(issues);
        }

        /** Whether any finding blocks the submission. */
        public boolean blocked() {
            return issues.stream().anyMatch(Issue::blocks);
        }

        /** The findings a submission keeps as "needs checking" flags. */
        public List<Issue> reviewFlags() {
            return issues.stream().filter(issue -> issue.level() == Level.REVIEW).toList();
        }
    }

    /** The visible image elements of a layout, as the image analysis reads them. */
    public record PlacedImage(String surfaceCode, String elementId, String assetId, List<String> inks,
                              ImageTone tone) {
    }

    /** Every finding of {@code document} drawn on {@code template}, with no print method: the template's rules only. */
    public static List<Issue> check(Object document, PrintConfig template, Map<String, Asset> assets) {
        return assess(document, template, assets, null, ImageReadings.NONE).issues();
    }

    /**
     * Every finding of {@code document} drawn on {@code template} under the effective {@code rule} (null when the
     * design has no print method yet: only the template's rules then), in print-area and z order, then the findings of
     * the whole design.
     */
    public static Result assess(Object document, PrintConfig template, Map<String, Asset> assets, PrintOption rule,
                                ImageReadings readings) {
        Map<?, ?> surfaces = document instanceof Map<?, ?> root && root.get("surfaces") instanceof Map<?, ?> s
                ? s : Map.of();
        DesignDocumentRules.PrintBlock block = rule == null ? null : DesignDocumentRules.printBlock(document);
        List<Issue> designIssues = new ArrayList<>();
        PrintColours.Count count = null;
        if (block != null) {
            List<PlacedImage> images = placedImages(document);
            LayoutInks inks = LayoutInks.of(document, block, images, readings.byAsset(), rule.whiteInk());
            count = PrintColours.count(inks.block(), rule, template.material(), inks.continuous(), designIssues);
            if (readings.skipped() > 0) {
                designIssues.add(new Issue("IMAGES_NOT_ANALYSED", Level.REVIEW, null, null, readings.skipped()
                        + " images were not read by the server: the coordinator checks their colours",
                        PrintColours.values("analysed", readings.byAsset().size(), "skipped", readings.skipped())));
            }
        }
        Context context = new Context(template, assets, rule, block, count, readings, new HashSet<>(),
                new HashSet<>());
        List<Issue> issues = new ArrayList<>();
        boolean content = false;
        for (PrintArea area : template.printAreas()) {
            if (!(surfaces.get(area.code()) instanceof Map<?, ?> surface)) {
                continue;
            }
            // Measured on the surface of the method's artwork form, as the studio draws it (owner decision N1): under
            // RECT_MEDIAN a tapered wall is the rectangle over the same u and v, not the sector.
            PrintSurface flat = rule == null ? PrintSurface.of(template.model(), area)
                    : PrintSurface.of(template.model(), area, rule.taperedCupArtwork());
            PrintFrames frames = block == null ? null : PrintFrames.of(rule, template.model(), area, flat);
            boolean painted = false;
            boolean background = false;
            if (surface.get("background") instanceof Map<?, ?> fill && !"none".equals(fill.get("kind"))) {
                painted = true;
                background = true;
            }
            List<?> elements = surface.get("elements") instanceof List<?> list ? list : List.of();
            List<Issue> found = new ArrayList<>();
            for (Object item : elements) {
                if (!(item instanceof Map<?, ?> element) || Boolean.TRUE.equals(element.get("hidden"))) {
                    continue;
                }
                painted = true;
                found.addAll(elementIssues(area.code(), flat, frames, background, element, context));
            }
            if (painted && frames != null && !frames.printed()) {
                issues.add(new Issue("SURFACE_NOT_IN_LAYOUT", Level.BLOCK, area.code(), null,
                        "The print layout does not print this face; move its content to a printed face",
                        PrintColours.values("printLayout", rule.printLayout())));
            }
            if (background && frames != null && frames.printed() && FRAMED_LAYOUTS.contains(rule.printLayout())
                    && template.model() instanceof CupModel) {
                issues.add(new Issue("BACKGROUND_IN_FRAMES", Level.BLOCK, area.code(), null,
                        "This layout prints only its frames; a background would cover the whole body - remove it or "
                                + "print all round", PrintColours.values("printLayout", rule.printLayout())));
            }
            issues.addAll(found);
            content |= painted;
        }
        if (!content) {
            issues.add(0, new Issue("EMPTY_DESIGN", null, null, "The design has nothing to print"));
        }
        issues.addAll(designIssues);
        return count == null ? new Result(issues, null, null, null)
                : new Result(issues, count.colours(), count.limit(), count.plates());
    }

    /**
     * The plates {@code document} takes under {@code rule} beyond the colours it counts: the white inks and the
     * underbase a method that does not count white still prints (design-3d-print plan §4.2). What the coordinator's
     * plate count defaults to above the colours they confirm; 0 for a layout with no ink list or without a rule.
     */
    public static int platesBeyondColours(Object document, PrintConfig template, PrintOption rule) {
        DesignDocumentRules.PrintBlock block = rule == null ? null : DesignDocumentRules.printBlock(document);
        if (block == null) {
            return 0;
        }
        boolean continuous = placedImages(document).stream().anyMatch(image -> image.tone() == ImageTone.CONTINUOUS);
        PrintColours.Count count = PrintColours.count(block, rule, template.material(), continuous,
                new ArrayList<>());
        return Math.max(count.plates() - count.colours(), 0);
    }

    /** What every element's rules read besides the element. */
    private record Context(PrintConfig template, Map<String, Asset> assets, PrintOption rule,
                           DesignDocumentRules.PrintBlock block, PrintColours.Count count, ImageReadings readings,
                           Set<String> readingsFlagged, Set<String> bareFlagged) {

        /** Whether the method's own findings apply: a method and a layout that lists its inks. */
        boolean printRules() {
            return block != null;
        }

        /** A finding the method's over-limit policy may soften to REVIEW. */
        Level softened() {
            return "REVIEW".equals(rule.overLimitPolicy()) ? Level.REVIEW : Level.BLOCK;
        }
    }

    /**
     * The visible image elements of {@code document}, in print-area and z order, each with the inks and tone
     * the studio wrote for it: what the server reads itself at submission ({@code DesignSubmissionService}), and falls
     * back on for an image it cannot read.
     */
    public static List<PlacedImage> placedImages(Object document) {
        if (!(document instanceof Map<?, ?> root) || !(root.get("surfaces") instanceof Map<?, ?> surfaces)) {
            return List.of();
        }
        List<PlacedImage> images = new ArrayList<>();
        for (Map.Entry<?, ?> entry : surfaces.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> surface)
                    || !(surface.get("elements") instanceof List<?> elements)) {
                continue;
            }
            for (Object item : elements) {
                if (item instanceof Map<?, ?> element && "image".equals(element.get("type"))
                        && !Boolean.TRUE.equals(element.get("hidden"))
                        && element.get("assetId") instanceof String assetId) {
                    List<String> inks = new ArrayList<>();
                    if (element.get("inks") instanceof List<?> declared) {
                        declared.forEach(hex -> {
                            if (hex instanceof String text) {
                                inks.add(text);
                            }
                        });
                    }
                    images.add(new PlacedImage(String.valueOf(entry.getKey()),
                            element.get("id") instanceof String id ? id : null, assetId, inks,
                            ImageTone.fromDeclared(element.get("tone") instanceof String tone ? tone : null)));
                }
            }
        }
        return images;
    }

    private static List<Issue> elementIssues(String code, PrintSurface surface, PrintFrames frames,
                                             boolean background, Map<?, ?> element, Context context) {
        PrintConfig template = context.template();
        String id = element.get("id") instanceof String text ? text : null;
        String type = element.get("type") instanceof String text ? text : "";
        List<Issue> issues = new ArrayList<>();
        try {
            Placement placement = Placement.of(element.get("placement"));
            switch (type) {
                case "image" -> {
                    double widthMm = positive(element.get("widthMm"));
                    double heightMm = positive(element.get("heightMm"));
                    Object assetId = element.get("assetId");
                    Asset asset = assetId instanceof String key ? context.assets().get(key) : null;
                    if (asset == null || !template.allowedFileFormats().contains(asset.contentType())
                            || asset.sizeBytes() > template.maxFileSizeMb() * 1024L * 1024L) {
                        issues.add(new Issue("ASSET_INVALID", code, id,
                                "The image is not one of this design's, or not of a type or size the template takes"));
                    } else {
                        double dpi = Math.min(effectiveDpi(asset.widthPx(), widthMm * placement.scale()),
                                effectiveDpi(asset.heightPx(), heightMm * placement.scale()));
                        if (dpi < template.minDpi()) {
                            issues.add(new Issue("DPI_BELOW_MIN", code, id, "The image reaches only "
                                    + Math.round(dpi) + " DPI where it is placed; the template needs "
                                    + template.minDpi(), Map.of("dpi", Math.round(dpi), "minDpi", template.minDpi())));
                        }
                    }
                    Box box = new Box(-widthMm / 2, -heightMm / 2, widthMm, heightMm);
                    Flip flip = new Flip(Boolean.TRUE.equals(element.get("flipX")),
                            Boolean.TRUE.equals(element.get("flipY")));
                    issues.addAll(areaIssues(code, id, surface, frames, placement, box, flip,
                            Boolean.TRUE.equals(element.get("wrap")), false));
                    if (context.printRules()) {
                        java.util.Optional<Issue> tone = toneIssue(code, id, element, context);
                        tone.ifPresent(issues::add);
                        readingIssue(code, id, assetId, context).ifPresent(issues::add);
                        if (tone.filter(Issue::blocks).isEmpty()) {
                            bareWhiteIssue(code, id, assetId, context).ifPresent(issues::add);
                        }
                    }
                }
                case "shape" -> {
                    double widthMm = positive(element.get("widthMm"));
                    double heightMm = positive(element.get("heightMm"));
                    // The plain shape behind it is ink too, and always reaches further than the frame.
                    LibraryBase.Size size = element.get("base") instanceof Map<?, ?> base
                            ? LibraryBase.size(String.valueOf(base.get("shape")), widthMm, heightMm)
                            : new LibraryBase.Size(widthMm, heightMm);
                    Box box = new Box(-size.width() / 2, -size.height() / 2, size.width(), size.height());
                    Flip flip = new Flip(Boolean.TRUE.equals(element.get("flipX")),
                            Boolean.TRUE.equals(element.get("flipY")));
                    issues.addAll(areaIssues(code, id, surface, frames, placement, box, flip,
                            Boolean.TRUE.equals(element.get("wrap")), false));
                }
                case "drawing" -> {
                    issues.addAll(areaIssues(code, id, surface, frames, placement, strokeBox(element.get("strokes")),
                            new Flip(false, false), false, false));
                    if (context.printRules()) {
                        strokeIssue(code, id, element.get("strokes"), placement, background, context)
                                .ifPresent(issues::add);
                    }
                }
                case "text" -> {
                    Object font = element.get("fontCode");
                    List<String> allowed = template.allowedFontCodes();
                    if (!(font instanceof String fontCode)) {
                        throw new IllegalArgumentException("fontCode");
                    }
                    if (allowed != null && !allowed.isEmpty() && !allowed.contains(fontCode)) {
                        issues.add(new Issue("FONT_NOT_ALLOWED", code, id, "The template does not allow this font"));
                    }
                    Box box = textBox(fontCode, element);
                    issues.addAll(box == null ? anchorIssues(code, id, surface, frames, placement)
                            : areaIssues(code, id, surface, frames, placement, box, new Flip(false, false),
                                    Boolean.TRUE.equals(element.get("wrap")), true));
                    if (context.printRules()) {
                        issues.addAll(textIssues(code, id, element, placement, background, context));
                    }
                }
                default -> throw new IllegalArgumentException("type");
            }
            if (context.printRules()) {
                transparencyIssue(code, id, element, context).ifPresent(issues::add);
            }
        } catch (IllegalArgumentException unreadable) {
            return List.of(new Issue("ELEMENT_INVALID", code, id, "The element cannot be read: " + unreadable.getMessage()));
        }
        return issues;
    }

    // ---- the print method's rules on one element ----

    /** A continuous image under a method of solid inks (plan §4.2 "Ảnh chụp, ảnh chuyển sắc"). */
    private static java.util.Optional<Issue> toneIssue(String code, String id, Map<?, ?> element, Context context) {
        String toneMode = context.rule().toneMode();
        ImageAnalysis reading = element.get("assetId") instanceof String key ? context.readings().byAsset().get(key)
                : null;
        ImageTone declared = ImageTone.fromDeclared(element.get("tone") instanceof String tone ? tone : null);
        if (LayoutInks.tone(declared, reading) != ImageTone.CONTINUOUS || "PHOTO".equals(toneMode)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new Issue("TONE_NOT_ALLOWED", context.softened(), code, id,
                "A photo or a gradient cannot be printed by this method's solid inks",
                PrintColours.values("tone", "continuous", "toneMode", toneMode)));
    }

    /**
     * What the server's reading leaves open (kltn-docs 12 BR-05): an image it could not read always sends the design to
     * the coordinator, who counts its colours by eye; one it read but cannot call flat or a photo does so only when the
     * count is at the limit, where one colour more would be too many, else it is a note. Said once per image: the same
     * image placed twice is flagged at its first place.
     */
    private static java.util.Optional<Issue> readingIssue(String code, String id, Object assetId, Context context) {
        ImageAnalysis reading = assetId instanceof String key ? context.readings().byAsset().get(key) : null;
        if (reading == null || reading.analysed() && reading.tone() != ImageTone.UNSURE
                || !context.readingsFlagged().add((String) assetId)) {
            return java.util.Optional.empty();
        }
        PrintColours.Count count = context.count();
        Map<String, Object> values = PrintColours.values("cause",
                reading.analysed() ? "MEASURED_TONE_UNSURE" : "NOT_MEASURABLE", "estimated", count.colours(), "limit",
                count.limit());
        if (reading.analysed()) {
            values.put("measuredInks", reading.colourCount());
            values.put("measuredTone", reading.tone().name());
            values.put("measuredColours", reading.dominantColours());
        } else {
            values.put("reason", reading.reason().name());
        }
        return java.util.Optional.of(new Issue("COLOR_COUNT_UNCERTAIN",
                !reading.analysed() || count.colours() >= count.limit() ? Level.REVIEW : Level.NOTE, code, id,
                reading.analysed() ? "The image's " + reading.colourCount() + " colours are an estimate"
                        : "The server cannot read this image's colours: the coordinator checks them", values));
    }

    /**
     * The white areas of an image a method without white ink leaves bare on a material that is not white (kltn-docs 12
     * BR-05): no ink and no refusal ({@link LayoutInks}), but the coordinator must see it before the plates are made -
     * an image that is all white prints nothing. Said once per image, as {@link #readingIssue}.
     */
    private static java.util.Optional<Issue> bareWhiteIssue(String code, String id, Object assetId, Context context) {
        ImageAnalysis reading = assetId instanceof String key ? context.readings().byAsset().get(key) : null;
        if (reading == null || !reading.nearWhite() || context.rule().whiteInk()
                || context.template().material().white() || !context.bareFlagged().add((String) assetId)) {
            return java.util.Optional.empty();
        }
        boolean allWhite = reading.tone() == ImageTone.FLAT && reading.dominantColours().stream()
                .allMatch(hex -> HexColour.parse(hex).map(HexColour::nearWhite).orElse(false));
        return java.util.Optional.of(new Issue("WHITE_AREAS_BARE", Level.REVIEW, code, id, allWhite
                ? "The image is all white and this method has no white ink: nothing of it prints"
                : "This method has no white ink: the image's white areas show the material",
                PrintColours.values("allWhite", allWhite)));
    }

    /** An element less than fully opaque under a method of solid inks only (plan §10.1 V18). */
    private static java.util.Optional<Issue> transparencyIssue(String code, String id, Map<?, ?> element,
                                                               Context context) {
        if (!"SOLID".equals(context.rule().toneMode()) || !(element.get("opacity") instanceof Number opacity)
                || opacity.doubleValue() >= 1) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new Issue("TRANSPARENCY_NOT_ALLOWED", context.softened(), code, id,
                "This method prints solid inks only: set the element to 100% opacity",
                PrintColours.values("opacity", round(opacity.doubleValue()))));
    }

    /** The thinnest drawn stroke, as placed, against the method's minimum line (white on a background: reverse). */
    private static java.util.Optional<Issue> strokeIssue(String code, String id, Object strokes, Placement placement,
                                                         boolean background, Context context) {
        if (!(strokes instanceof List<?> list)) {
            return java.util.Optional.empty();
        }
        Issue thinnest = null;
        double thinnestMm = Double.POSITIVE_INFINITY;
        for (Object item : list) {
            if (item instanceof Map<?, ?> stroke && !"erase".equals(stroke.get("mode"))
                    && stroke.get("sizeMm") instanceof Number size) {
                double placed = size.doubleValue() * placement.scale();
                Issue issue = lineIssue(code, id, placed, background
                        && PrintColours.isWhite(context.block(), stroke.get("color")), context);
                if (issue != null && placed < thinnestMm) {
                    thinnest = issue;
                    thinnestMm = placed;
                }
            }
        }
        return java.util.Optional.ofNullable(thinnest);
    }

    /** A text's size and its outline's width, as placed, against the method's minimums. */
    private static List<Issue> textIssues(String code, String id, Map<?, ?> element, Placement placement,
                                          boolean background, Context context) {
        List<Issue> issues = new ArrayList<>();
        boolean reverse = background && PrintColours.isWhite(context.block(), element.get("color"));
        BigDecimal minimum = reverse ? context.rule().minReverseTextPt() : context.rule().minTextPt();
        if (minimum != null && element.get("sizePt") instanceof Number size
                && size.doubleValue() * placement.scale() < minimum.doubleValue()) {
            issues.add(new Issue("TEXT_TOO_SMALL", Level.NOTE, code, id, "The text is smaller than "
                    + minimum.toPlainString() + " pt, the smallest this method prints"
                    + (reverse ? " reversed out of a background" : ""),
                    PrintColours.values("sizePt", round(size.doubleValue() * placement.scale()), "minPt",
                            minimum.doubleValue(), "reverse", reverse)));
        }
        if (element.get("outline") instanceof Map<?, ?> outline && outline.get("widthMm") instanceof Number width) {
            Issue thin = lineIssue(code, id, width.doubleValue() * placement.scale(),
                    background && PrintColours.isWhite(context.block(), outline.get("color")), context);
            if (thin != null) {
                issues.add(thin);
            }
        }
        return issues;
    }

    private static Issue lineIssue(String code, String id, double placedMm, boolean reverse, Context context) {
        BigDecimal minimum = reverse ? context.rule().minReverseLineMm() : context.rule().minLineMm();
        if (minimum == null || placedMm >= minimum.doubleValue()) {
            return null;
        }
        return new Issue("TOO_THIN", Level.NOTE, code, id, "A line is thinner than " + minimum.toPlainString()
                + " mm, the thinnest this method prints" + (reverse ? " reversed out of a background" : ""),
                PrintColours.values("sizeMm", round(placedMm), "minMm", minimum.doubleValue(), "reverse", reverse));
    }

    private static double round(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    // ---- geometry: the studio's, in the same order of operations ----

    /** An element's placement: where its centre sits on the surface, its turn in degrees, its scale. */
    private record Placement(double u, double v, double rotationDeg, double scale) {
        static Placement of(Object value) {
            if (!(value instanceof Map<?, ?> placement)) {
                throw new IllegalArgumentException("placement");
            }
            return new Placement(number(placement.get("u")), number(placement.get("v")),
                    number(placement.get("rotationDeg")), positive(placement.get("scale")));
        }
    }

    /** An element's box in its own frame, before scale. */
    private record Box(double x, double y, double width, double height) {
    }

    private record Flip(boolean x, boolean y) {
    }

    /**
     * Where an element sits. {@code OUTSIDE_PRINT_AREA} when it covers none of the print area, or reaches past it
     * without covering all of it (an element covering the whole area is a background, cut to the area, and nothing more
     * is asked of it - V17). Under a print method the frames replace the area's edge: past them by more than the bleed
     * is outside; then the seam, then the safe lines. A text, as the studio has it, is never a background, and its
     * anchor is held to the area as well as its lines (C11).
     */
    private static List<Issue> areaIssues(String code, String id, PrintSurface surface, PrintFrames frames,
                                          Placement placement, Box box, Flip flip, boolean wrap, boolean text) {
        boolean wrapped = wrap && surface.sector();
        List<PrintSurface.Point> outline = pulledIn(outline(surface, placement, box, flip, wrapped));
        // On a sector the inner arc is concave: the middle of a straight edge leaves the area before its corners do.
        List<PrintSurface.Point> points = surface.sector() && !wrapped ? alongEdges(outline) : outline;
        if (!overlapsArea(surface, outline)) {
            return List.of(new Issue("OUTSIDE_PRINT_AREA", code, id,
                    "The element lies outside the print area and would be cut off"));
        }
        // A background covers all of the area: what reaches past it is cut to the area, on purpose.
        if (!text && surface.areaSamples().stream().allMatch(p -> inPolygon(p, outline))) {
            return List.of();
        }
        PrintSurface.Placed at = surface.toFlat(placement.u(), placement.v());
        PrintSurface.Point anchor = new PrintSurface.Point(at.x(), at.y());
        if (frames == null) {
            if (text && !surface.contains(anchor)) {
                return List.of(new Issue("OUTSIDE_PRINT_AREA", code, id, "The text is anchored outside the print area"));
            }
            return points.stream().anyMatch(p -> !surface.contains(p))
                    ? List.of(new Issue("OUTSIDE_PRINT_AREA", code, id,
                            "The element reaches past the print area and would be cut off"))
                    : List.of();
        }
        if (!frames.printed()) {
            return List.of();
        }
        // Sampled along every edge here, also on a rectangle: a frame or a seam may cut an edge between its corners.
        List<PrintSurface.Uv> uv = new ArrayList<>(alongEdges(outline).stream().map(surface::toSurface).toList());
        if (text) {
            uv.add(0, surface.toSurface(anchor));
        }
        return frameIssues(code, id, frames, uv, text ? "The text" : "The element");
    }

    /**
     * A text's box as the studio lays it out ({@link TextMetrics}), narrowed by {@value #TEXT_SLACK_SHARE} of its width
     * and {@value #TEXT_SLACK_MM} mm: the table is the studio's canvas measured letter by letter and pair by pair, and a
     * longer run of letters (a ligature, a contextual form) comes out up to about 0.3 % off. The slack keeps a text the
     * studio passed right at an edge from being refused here. Null when the text cannot be measured.
     */
    private static Box textBox(String fontCode, Map<?, ?> element) {
        if (!(element.get("content") instanceof String content) || !(element.get("sizePt") instanceof Number size)
                || !(element.get("lineHeight") instanceof Number lineHeight)) {
            return null;
        }
        double spacing = element.get("letterSpacingEm") instanceof Number em ? em.doubleValue() : 0;
        return TextMetrics.measure(fontCode, Boolean.TRUE.equals(element.get("bold")),
                        Boolean.TRUE.equals(element.get("italic")), size.doubleValue(), lineHeight.doubleValue(),
                        spacing, content)
                .map(measured -> {
                    double width = Math.max(0, measured.widthMm()
                            - measured.widthMm() * TEXT_SLACK_SHARE - TEXT_SLACK_MM);
                    return new Box(-width / 2, -measured.heightMm() / 2, width, measured.heightMm());
                })
                .orElse(null);
    }

    /**
     * Where a text element is anchored, when its lines cannot be measured (a font or a letter {@link TextMetrics} does
     * not hold): on the print area, and under a print method in a frame and off the seam. How far it then reaches is
     * left to the studio's own preflight.
     */
    private static List<Issue> anchorIssues(String code, String id, PrintSurface surface, PrintFrames frames,
                                            Placement placement) {
        PrintSurface.Placed anchor = surface.toFlat(placement.u(), placement.v());
        PrintSurface.Point point = new PrintSurface.Point(anchor.x(), anchor.y());
        if (frames == null) {
            return surface.contains(point) ? List.of() : List.of(new Issue("OUTSIDE_PRINT_AREA", code, id,
                    "The text is anchored outside the print area"));
        }
        if (!frames.printed()) {
            return List.of();
        }
        return frameIssues(code, id, frames, List.of(surface.toSurface(point)), "The text's anchor");
    }

    /** The frame, the seam and the safe lines, on an element's points in surface coordinates. */
    private static List<Issue> frameIssues(String code, String id, PrintFrames frames, List<PrintSurface.Uv> uv,
                                           String what) {
        PrintFrames.Window frame = frames.frameOf(uv);
        if (frame == null) {
            return List.of(new Issue("OUTSIDE_PRINT_AREA", Level.BLOCK, code, id, what + " reaches past "
                    + (frames.framed() ? "the print frame" : "the print area") + " and would be cut off",
                    PrintColours.values("framed", frames.framed(), "bleedMm", round(frames.bleed()))));
        }
        if (frames.onSeam(uv)) {
            boolean overlap = "OVERLAP".equals(frames.seamMode());
            return List.of(new Issue("ON_SEAM", overlap ? Level.NOTE : Level.BLOCK, code, id, overlap
                    ? what + " lies on the seam, where the print overlaps itself and comes out darker"
                    : what + " lies on the seam, which is not printed", PrintColours.values("seamMode",
                    frames.seamMode(), "seamGapMm", round(frames.seamGap()))));
        }
        List<String> crossed = frames.safeLinesCrossed(frame, uv);
        if (crossed.isEmpty()) {
            return List.of();
        }
        return List.of(new Issue("CROSSES_SAFE_AREA", Level.NOTE, code, id, what + " is past the safe line ("
                + String.join(", ", crossed) + "): it may be trimmed or bend out of sight",
                PrintColours.values("sides", crossed, "safeTopMm", round(frames.safeTop()), "safeBottomMm",
                        round(frames.safeBottom()), "safeSideMm", round(frames.safeSide()))));
    }

    /**
     * Whether the element covers any of the area: an edge runs through it, or the element encloses it. A background
     * larger than the area has every corner outside it yet covers all of it, so corners alone are not enough.
     */
    private static boolean overlapsArea(PrintSurface surface, List<PrintSurface.Point> outline) {
        PrintSurface.Placed centre = surface.toFlat((surface.uFrom() + surface.uTo()) / 2,
                (surface.vFrom() + surface.vTo()) / 2);
        return alongEdges(outline).stream().anyMatch(surface::contains)
                || inPolygon(new PrintSurface.Point(centre.x(), centre.y()), outline);
    }

    /** The four corners through the element's matrix, or, wrapped round a cup, its top and bottom edges as strips. */
    private static List<PrintSurface.Point> outline(PrintSurface surface, Placement placement, Box box, Flip flip,
                                                    boolean wrapped) {
        double right = box.x() + box.width();
        double bottom = box.y() + box.height();
        List<PrintSurface.Point> points = new ArrayList<>();
        if (!wrapped) {
            PrintSurface.Placed at = surface.toFlat(placement.u(), placement.v());
            double[] m = multiply(translate(at.x(), at.y()), multiply(
                    rotate(at.uprightRad() + placement.rotationDeg() * Math.PI / 180),
                    scale(placement.scale() * (flip.x() ? -1 : 1), placement.scale() * (flip.y() ? -1 : 1))));
            for (double[] corner : new double[][] {{box.x(), box.y()}, {right, box.y()}, {right, bottom},
                    {box.x(), bottom}}) {
                points.add(apply(m, corner[0], corner[1]));
            }
            return points;
        }
        for (double y : new double[] {box.y(), bottom}) {
            List<PrintSurface.Point> edge = new ArrayList<>();
            for (int i = 0; i < WRAP_OUTLINE_SAMPLES; i++) {
                double xc = box.x() + box.width() * i / (WRAP_OUTLINE_SAMPLES - 1);
                edge.add(apply(wrapStrip(placement, surface, xc), xc, y));
            }
            if (y == bottom) {
                java.util.Collections.reverse(edge);
            }
            points.addAll(edge);
        }
        return points;
    }

    /**
     * The strip of a wrapped element whose source column is centred at local {@code xc}: placed at the arc offset of
     * that column and turned to its own upright, so the strips follow the circumference. Rotation is ignored.
     */
    private static double[] wrapStrip(Placement placement, PrintSurface surface, double xc) {
        PrintSurface.Placed at = surface.toFlat(arcOffsetU(surface, placement, xc), placement.v());
        double s = placement.scale();
        return multiply(translate(at.x(), at.y()), multiply(rotate(at.uprightRad()),
                multiply(scale(s, s), translate(-xc, 0))));
    }

    /** Surface {@code u} of the point {@code localX} mm right of a wrapped element's centre: same arc length per mm. */
    private static double arcOffsetU(PrintSurface surface, Placement placement, double localX) {
        double u = placement.u();
        double v = placement.v();
        PrintSurface.Placed a = surface.toFlat(u, v);
        PrintSurface.Placed b = surface.toFlat(u + 1, v);
        double dPhi = b.uprightRad() - a.uprightRad();
        double chord = Math.hypot(b.x() - a.x(), b.y() - a.y());
        double perFlatMm = dPhi == 0 || chord == 0 ? 1 : 2 * Math.sin(dPhi / 2) / (dPhi * chord);
        return u + localX * placement.scale() * perFlatMm;
    }

    /**
     * A drawing's box: the bounds of its stroke points grown by how far the brush reaches, {@code 0.75 x size} at full
     * pressure plus a hair for the round cap - the studio's {@code strokeReachMm}.
     */
    private static Box strokeBox(Object value) {
        if (!(value instanceof List<?> strokes)) {
            throw new IllegalArgumentException("strokes");
        }
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (Object item : strokes) {
            if (!(item instanceof Map<?, ?> stroke) || !(stroke.get("points") instanceof List<?> points)) {
                throw new IllegalArgumentException("stroke");
            }
            double reach = 0.75 * positive(stroke.get("sizeMm")) + 0.01;
            for (Object point : points) {
                if (!(point instanceof List<?> xy) || xy.size() < 2) {
                    throw new IllegalArgumentException("stroke point");
                }
                double x = number(xy.get(0));
                double y = number(xy.get(1));
                minX = Math.min(minX, x - reach);
                minY = Math.min(minY, y - reach);
                maxX = Math.max(maxX, x + reach);
                maxY = Math.max(maxY, y + reach);
            }
        }
        return minX == Double.POSITIVE_INFINITY ? new Box(0, 0, 0, 0)
                : new Box(minX, minY, maxX - minX, maxY - minY);
    }

    /** Every point moved {@value #EDGE_TOLERANCE_MM} mm towards the outline's centre. */
    private static List<PrintSurface.Point> pulledIn(List<PrintSurface.Point> outline) {
        double cx = outline.stream().mapToDouble(PrintSurface.Point::x).sum() / outline.size();
        double cy = outline.stream().mapToDouble(PrintSurface.Point::y).sum() / outline.size();
        List<PrintSurface.Point> pulled = new ArrayList<>(outline.size());
        for (PrintSurface.Point p : outline) {
            double distance = Math.hypot(cx - p.x(), cy - p.y());
            if (distance <= EDGE_TOLERANCE_MM) {
                pulled.add(p);
            } else {
                double k = EDGE_TOLERANCE_MM / distance;
                pulled.add(new PrintSurface.Point(p.x() + (cx - p.x()) * k, p.y() + (cy - p.y()) * k));
            }
        }
        return pulled;
    }

    /** Each vertex of a closed outline and evenly spaced points on the edge that starts there. */
    private static List<PrintSurface.Point> alongEdges(List<PrintSurface.Point> outline) {
        List<PrintSurface.Point> points = new ArrayList<>(outline.size() * EDGE_SEGMENTS);
        for (int i = 0; i < outline.size(); i++) {
            PrintSurface.Point a = outline.get(i);
            PrintSurface.Point b = outline.get((i + 1) % outline.size());
            for (int k = 0; k < EDGE_SEGMENTS; k++) {
                points.add(new PrintSurface.Point(a.x() + (b.x() - a.x()) * k / EDGE_SEGMENTS,
                        a.y() + (b.y() - a.y()) * k / EDGE_SEGMENTS));
            }
        }
        return points;
    }

    /** Even-odd ray casting; a polygon needs three vertices. */
    private static boolean inPolygon(PrintSurface.Point p, List<PrintSurface.Point> polygon) {
        if (polygon.size() < 3) {
            return false;
        }
        boolean inside = false;
        PrintSurface.Point previous = polygon.get(polygon.size() - 1);
        for (PrintSurface.Point current : polygon) {
            boolean crosses = current.y() > p.y() != previous.y() > p.y();
            if (crosses && p.x() < (previous.x() - current.x()) * (p.y() - current.y())
                    / (previous.y() - current.y()) + current.x()) {
                inside = !inside;
            }
            previous = current;
        }
        return inside;
    }

    /** The resolution an image reaches once placed: pixels over inches. */
    private static double effectiveDpi(int naturalPx, double placedMm) {
        return naturalPx / (placedMm / MM_PER_INCH);
    }

    // ---- 2D affine matrices, canvas setTransform(a, b, c, d, e, f) order ----

    private static double[] multiply(double[] m1, double[] m2) {
        return new double[] {
                m1[0] * m2[0] + m1[2] * m2[1],
                m1[1] * m2[0] + m1[3] * m2[1],
                m1[0] * m2[2] + m1[2] * m2[3],
                m1[1] * m2[2] + m1[3] * m2[3],
                m1[0] * m2[4] + m1[2] * m2[5] + m1[4],
                m1[1] * m2[4] + m1[3] * m2[5] + m1[5]};
    }

    private static double[] translate(double x, double y) {
        return new double[] {1, 0, 0, 1, x, y};
    }

    private static double[] rotate(double rad) {
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        return new double[] {cos, sin, -sin, cos, 0, 0};
    }

    private static double[] scale(double sx, double sy) {
        return new double[] {sx, 0, 0, sy, 0, 0};
    }

    private static PrintSurface.Point apply(double[] m, double x, double y) {
        return new PrintSurface.Point(m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]);
    }

    // ---- reading the layout ----

    private static double number(Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
            return number.doubleValue();
        }
        throw new IllegalArgumentException("a number is missing");
    }

    private static double positive(Object value) {
        double number = number(value);
        if (number <= 0) {
            throw new IllegalArgumentException("a size is not positive");
        }
        return number;
    }

    /** The issues as plain maps for an API response, leaving out what an issue does not have. */
    public static List<Map<String, Object>> asMaps(List<Issue> issues) {
        List<Map<String, Object>> maps = new ArrayList<>(issues.size());
        for (Issue issue : issues) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("rule", issue.rule());
            map.put("level", issue.level().name());
            if (issue.surfaceCode() != null) {
                map.put("surfaceCode", issue.surfaceCode());
            }
            if (issue.elementId() != null) {
                map.put("elementId", issue.elementId());
            }
            map.put("message", issue.message());
            if (!issue.values().isEmpty()) {
                map.put("values", issue.values());
            }
            maps.add(map);
        }
        return maps;
    }
}
