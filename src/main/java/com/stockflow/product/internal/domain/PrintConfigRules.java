package com.stockflow.product.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintFont;
import com.stockflow.product.api.ProductModel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What makes a customization template valid (kltn-docs 01 §4.10, BR-21), and the print areas it computes.
 *
 * <p>A Sales Manager supplies the product's sizes and, per area, only its name. Where each area
 * lies and what shape it has follow from the model: a cup has one wall, {@code BODY}, an annular sector (a rectangle if
 * the wall is straight); a bag has four sides, {@code FRONT} and {@code BACK} as wide as the bag, {@code LEFT} and
 * {@code RIGHT} as deep as its gusset, all as tall as the bag less its top fold; a box has six faces, those four as
 * tall as the box, the lid {@code TOP} and the base {@code BOTTOM}. Accepting a shape from the client would let the
 * stored outline disagree with the geometry the browser and the preflight compute from the same model. An area
 * is where the customer's artwork may sit and nothing more: no bleed, no safe margin, no glue flap - the printer adds
 * what the press needs (kltn-docs 01 §4.10, owner decision 2026-12-01).</p>
 *
 * <p>Pure and stateless; every refusal but a font the studio does not offer ({@code VALIDATION_FAILED}, the contract
 * the back office was given for BE-18) is {@code PRINT_CONFIG_INVALID} with the reason, and names the request field it
 * is about in {@code fieldErrors} (FE request 2026-11-18 BE-12): {@code model.heightMm}, {@code printAreas[1].name} -
 * the paths of {@code CustomizationTemplateRequest}, a print area by its index in the request - so the back office puts
 * the refusal next to the input that caused it. Each field error carries the English reason as its message and the
 * rule's {@code code} ({@code Range}, {@code OneOf}, {@code NoBand}, ...); a rule about two fields names both.</p>
 */
public final class PrintConfigRules {

    /** The MIME types a design asset can be ({@code FileCategory.DESIGN_ASSET}); a template narrows them. */
    public static final Set<String> ASSET_TYPES = Set.of("image/png", "image/jpeg", "image/webp");
    /** kltn-docs 01 §4.10: paper, kraft, PET and PP (PP added 2026-12-02); the code is read from the {@code .glb}. */
    /** A design asset is at most a design render's size; no template may allow more. */
    public static final int MAX_FILE_SIZE_MB = 50;
    /** The print resolution a template defaults to (open question B34). */
    public static final int DEFAULT_MIN_DPI = 300;

    /** Below this a cone's apex is so close that the unrolled band's geometry stops meaning anything. */
    static final int MIN_CUP_DIAMETER_MM = 10;
    /** A rule code: a number outside the range its field allows. */
    private static final String RANGE = "Range";
    /** A rule code: a value outside the set its field allows. */
    private static final String ONE_OF = "OneOf";

    private static final List<String> BAG_SIDES = List.of("FRONT", "BACK", "LEFT", "RIGHT");
    /** The lid first: the face a box is known by, and the only one a one-sided print is on. */
    private static final List<String> BOX_FACES = List.of("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
    private static final String CUP_WALL = "BODY";

    private PrintConfigRules() {
    }

    /** What a Sales Manager supplies for one area; the rest is computed. */
    public record AreaSpec(String code, String name) {
    }

    /** The template's own limits. */
    public record Limits(int minDpi, List<String> allowedFileFormats, int maxFileSizeMb,
                         List<String> allowedFontCodes) {
    }

    /** {@code limits} checked; the file formats deduplicated in the order given. */
    public static Limits requireValid(Limits limits) {
        if (limits.minDpi() < 72 || limits.minDpi() > 2400) {
            throw invalid("minDpi", RANGE, "The minimum resolution must be between 72 and 2400 dpi");
        }
        if (limits.allowedFileFormats() == null || limits.allowedFileFormats().isEmpty()) {
            throw invalid("allowedFileFormats", "NotEmpty", "A template must allow at least one file type");
        }
        // An immutable list refuses contains(null) with an exception of its own; look element by element. The request's
        // own list, before deduplication, so the index names the entry the client sent.
        for (int i = 0; i < limits.allowedFileFormats().size(); i++) {
            String format = limits.allowedFileFormats().get(i);
            if (format == null) {
                throw invalid("allowedFileFormats[" + i + "]", "NotNull", "A file type cannot be empty");
            }
            if (!ASSET_TYPES.contains(format)) {
                throw invalid("allowedFileFormats[" + i + "]", ONE_OF,
                        "Allowed file types are image/png, image/jpeg and image/webp, not " + format);
            }
        }
        List<String> formats = new ArrayList<>(new java.util.LinkedHashSet<>(limits.allowedFileFormats()));
        if (limits.maxFileSizeMb() < 1 || limits.maxFileSizeMb() > MAX_FILE_SIZE_MB) {
            throw invalid("maxFileSizeMb", RANGE,
                    "The largest upload must be between 1 and " + MAX_FILE_SIZE_MB + " MB");
        }
        List<String> fonts = limits.allowedFontCodes();
        if (fonts != null) {
            if (fonts.isEmpty()) {
                throw invalid("allowedFontCodes", "NotEmpty", "List at least one font, or allow every font");
            }
            for (int i = 0; i < fonts.size(); i++) {
                String font = fonts.get(i);
                if (font == null || font.isBlank() || font.length() > 64) {
                    throw invalid("allowedFontCodes[" + i + "]", "Size", "A font code must be 1 to 64 characters");
                }
                if (!PrintFont.isKnown(font)) {
                    // A font the studio does not offer would narrow the template to nothing a customer can use.
                    // VALIDATION_FAILED, as the product owner set the contract (BE-18), the field named as one.
                    String reason = "Font " + font + " is not one the design studio offers";
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, reason, List.of(FieldError.localized(
                            "allowedFontCodes", reason, ONE_OF, "refusal.printConfig.fontUnknown", font)),
                            Map.of(), "refusal.printConfig.fontUnknown", font);
                }
            }
            fonts = List.copyOf(new java.util.LinkedHashSet<>(fonts));
        }
        return new Limits(limits.minDpi(), List.copyOf(formats), limits.maxFileSizeMb(), fonts);
    }

    /**
     * The print areas of {@code model}, one per {@code specs} entry, in the order the model defines them.
     *
     * @throws BusinessException {@code PRINT_CONFIG_INVALID} for a model with impossible sizes, an area the model does
     *         not have, or a missing or repeated one
     */
    public static List<PrintArea> areas(ProductModel model, List<AreaSpec> specs) {
        Map<String, AreaSpec> byCode = new LinkedHashMap<>();
        // Where each area is in the request: a refusal names printAreas[i], the entry the client sent.
        List<AreaSpec> listed = specs == null ? List.of() : specs;
        for (int i = 0; i < listed.size(); i++) {
            AreaSpec spec = listed.get(i);
            String at = "printAreas[" + i + "]";
            if (spec.code() == null || byCode.put(spec.code(), spec) != null) {
                throw invalid(at + ".code", spec.code() == null ? "NotNull" : "Duplicate",
                        "Each print area is listed once, by its code");
            }
            if (spec.name() == null || spec.name().isBlank() || spec.name().length() > 255) {
                throw invalid(at + ".name", "Size",
                        "Print area " + spec.code() + " needs a name of at most 255 characters");
            }
        }
        return switch (model) {
            case CupModel cup -> cupAreas(cup, byCode);
            case BagModel bag -> bagAreas(bag, byCode);
            case BoxModel box -> boxAreas(box, byCode);
        };
    }

    private static List<PrintArea> cupAreas(CupModel cup, Map<String, AreaSpec> byCode) {
        requireCup(cup);
        requireCodes(byCode, List.of(CUP_WALL), "A cup has one print area, BODY");
        AreaSpec wall = byCode.get(CUP_WALL);
        double slant = CupGeometry.slant(cup);
        double bandHeight = slant - cup.bandTopOffsetMm() - cup.bandBottomOffsetMm();
        if (CupGeometry.isCylindrical(cup)) {
            return List.of(new PrintArea(CUP_WALL, wall.name(), 0, 0, mm(Math.PI * cup.topDiameterMm()),
                    mm(bandHeight), new PrintAreaShape.Rect(), "body"));
        }
        CupGeometry.Sector sector = CupGeometry.sector(cup);
        CupGeometry.Box box = CupGeometry.box(sector);
        return List.of(new PrintArea(CUP_WALL, wall.name(), 0, 0, mm(box.width()), mm(box.height()),
                new PrintAreaShape.AnnularSector(sector.trimInnerMm(), sector.trimOuterMm(), sector.sweepRad()),
                "body"));
    }

    private static List<PrintArea> bagAreas(BagModel bag, Map<String, AreaSpec> byCode) {
        requireBag(bag);
        requireCodes(byCode, BAG_SIDES, "A bag has four print areas: FRONT, BACK, LEFT and RIGHT");
        double printable = mm(bag.heightMm() - bag.topFoldMm() - bag.bottomMarginMm());
        List<PrintArea> areas = new ArrayList<>(4);
        for (String code : BAG_SIDES) {
            AreaSpec side = byCode.get(code);
            double width = mm(code.equals("FRONT") || code.equals("BACK") ? bag.widthMm() : bag.gussetMm());
            areas.add(new PrintArea(code, side.name(), 0, 0, width, printable, new PrintAreaShape.Rect(),
                    code.toLowerCase(java.util.Locale.ROOT)));
        }
        return List.copyOf(areas);
    }

    /** Every face of the closed box whole, to its edges: a box has no fold and no margin to take off. */
    private static List<PrintArea> boxAreas(BoxModel box, Map<String, AreaSpec> byCode) {
        requireBox(box);
        requireCodes(byCode, BOX_FACES,
                "A box has six print areas: TOP, FRONT, BACK, LEFT, RIGHT and BOTTOM");
        List<PrintArea> areas = new ArrayList<>(BOX_FACES.size());
        for (String code : BOX_FACES) {
            double width = switch (code) {
                case "LEFT", "RIGHT" -> box.depthMm();
                default -> box.widthMm();
            };
            double height = switch (code) {
                case "TOP", "BOTTOM" -> box.depthMm();
                default -> box.heightMm();
            };
            areas.add(new PrintArea(code, byCode.get(code).name(), 0, 0, mm(width), mm(height),
                    new PrintAreaShape.Rect(), code.toLowerCase(java.util.Locale.ROOT)));
        }
        return List.copyOf(areas);
    }

    private static void requireCup(CupModel cup) {
        requirePositive(cup.topDiameterMm(), "model.topDiameterMm", "top diameter");
        requirePositive(cup.bottomDiameterMm(), "model.bottomDiameterMm", "bottom diameter");
        requirePositive(cup.heightMm(), "model.heightMm", "height");
        requireNonNegative(cup.rimMm(), "model.rimMm", "rim");
        String small = "A cup's diameters and height are at least " + MIN_CUP_DIAMETER_MM + " mm";
        if (cup.topDiameterMm() < MIN_CUP_DIAMETER_MM) {
            throw invalid("model.topDiameterMm", RANGE, small);
        }
        if (cup.bottomDiameterMm() < MIN_CUP_DIAMETER_MM) {
            throw invalid("model.bottomDiameterMm", RANGE, small);
        }
        if (cup.heightMm() < MIN_CUP_DIAMETER_MM) {
            throw invalid("model.heightMm", RANGE, small);
        }
        requireNonNegative(cup.bandTopOffsetMm(), "model.bandTopOffsetMm", "band top offset");
        requireNonNegative(cup.bandBottomOffsetMm(), "model.bandBottomOffsetMm", "band bottom offset");
        if (cup.bottomDiameterMm() > cup.topDiameterMm()) {
            throw invalid("model.bottomDiameterMm", "BaseWiderThanRim", "A cup's base cannot be wider than its rim");
        }
        if (cup.bandTopOffsetMm() + cup.bandBottomOffsetMm() >= CupGeometry.slant(cup)) {
            throw invalidTogether("NoBand", "The unprinted offsets leave no band to print on", "model.bandTopOffsetMm",
                    "model.bandBottomOffsetMm");
        }
        requireMaterialCode(cup.material());
    }

    private static void requireBag(BagModel bag) {
        requirePositive(bag.widthMm(), "model.widthMm", "width");
        requirePositive(bag.gussetMm(), "model.gussetMm", "gusset");
        requirePositive(bag.heightMm(), "model.heightMm", "height");
        requireNonNegative(bag.topFoldMm(), "model.topFoldMm", "top fold");
        requireNonNegative(bag.bottomMarginMm(), "model.bottomMarginMm", "bottom margin");
        // kltn-docs 01 §4.10 (2026-12-03): both unprinted bands are measured on the file, and must leave a side to print.
        if (bag.topFoldMm() + bag.bottomMarginMm() >= bag.heightMm()) {
            throw invalidTogether("NoPrintedHeight", "A bag's top fold and bottom margin leave no height to print on",
                    "model.topFoldMm", "model.bottomMarginMm");
        }
        requireMaterialCode(bag.material());
    }

    private static void requireBox(BoxModel box) {
        requirePositive(box.widthMm(), "model.widthMm", "width");
        requirePositive(box.depthMm(), "model.depthMm", "depth");
        requirePositive(box.heightMm(), "model.heightMm", "height");
        requireMaterialCode(box.material());
    }

    /**
     * A material code's form; which codes exist, for which shape, is data ({@code product.print_materials}), checked
     * by the service against the catalogue (product owner, 2026-12-20).
     */
    private static void requireMaterialCode(String material) {
        if (material == null || !PrintMaterial.CODE.matcher(material).matches()) {
            throw invalid("model.material", "Pattern",
                    "A model's material is a print material code: lower-case letters and digits joined by hyphens");
        }
    }

    /** A wrong set of areas is about the list as a whole: the field is {@code printAreas}. */
    private static void requireCodes(Map<String, AreaSpec> byCode, List<String> expected, String message) {
        if (!new HashSet<>(expected).equals(byCode.keySet())) {
            throw invalid("printAreas", "PrintAreaSet", message);
        }
    }

    private static void requirePositive(double value, String field, String what) {
        if (!(value > 0) || value > 2000) {
            throw invalid(field, RANGE, "The " + what + " must be more than 0 and at most 2000 mm");
        }
    }

    private static void requireNonNegative(double value, String field, String what) {
        if (!(value >= 0) || value > 2000) {
            throw invalid(field, RANGE, "The " + what + " must be 0 or more and at most 2000 mm");
        }
    }

    /** Millimetres as the print area columns keep them: two decimals. */
    static double mm(double value) {
        return Math.round(value * 100) / 100.0;
    }

    /**
     * {@code PRINT_CONFIG_INVALID} for {@code reason}, naming the request field at fault and the rule it broke. Public:
     * the web mapper and the service refuse the parts of a request this class never sees (the model's kind, a missing
     * measurement, the template's code and name) with the same shape.
     *
     * @param field the request path ({@code model.heightMm}, {@code printAreas[0].name})
     * @param rule  the rule's code, stable for a client to branch on; the English {@code reason} is its message
     */
    public static BusinessException invalid(String field, String rule, String reason) {
        return new BusinessException(ErrorCode.PRINT_CONFIG_INVALID, reason,
                List.of(new FieldError(field, reason, rule)));
    }

    /** The same for a rule about several fields at once: each is named, with the one reason. */
    private static BusinessException invalidTogether(String rule, String reason, String... fields) {
        return new BusinessException(ErrorCode.PRINT_CONFIG_INVALID, reason,
                java.util.Arrays.stream(fields).map(field -> new FieldError(field, reason, rule)).toList());
    }
}
