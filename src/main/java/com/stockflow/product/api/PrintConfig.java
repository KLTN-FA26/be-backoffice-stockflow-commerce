package com.stockflow.product.api;

import java.util.List;
import java.util.UUID;

/**
 * A customization template: what a customer may print on one variant, and where (kltn-docs 01 §4.10, BR-21; 12 BR-02).
 * Stored in {@code product.customization_templates} and {@code product.print_areas}.
 *
 * @param templateId         the template's id
 * @param productId          the product the variant belongs to
 * @param variantId          the variant (quy cách) the template hangs off
 * @param sku                that variant's SKU
 * @param code               unique per variant
 * @param name               what the customer is shown
 * @param minDpi             the lowest effective resolution an image may be placed at (kltn-docs 12 BR-05, B34)
 * @param allowedFileFormats MIME types a customer may upload into a design on this template
 * @param maxFileSizeMb      the largest upload, in megabytes
 * @param allowedFontCodes   the fonts a design may use, or null for every font the studio offers
 * @param active             whether customers may start designs on it; at most one per variant
 * @param model              the parametric product the areas are computed from
 * @param printAreas         the printable surfaces, in display order
 * @param referenceFileKey   storage key of the reference die-line the Sales Manager attached, or null
 * @param referenceFileName  that file's name as uploaded, or null
 * @param version            optimistic-lock version: moves with every write, renaming and (de)activation included
 * @param model3d            the {@code .glb} the model was measured from and its print-area-to-mesh map; never null
 * @param printVersion       the print version: moves only when what a customer's exported files are drawn on
 *                           changes (product owner, 2026-11-20, decision 1) - the model and its print areas'
 *                           geometry; the resolution, file formats and size, and
 *                           fonts; the {@code .glb} and its mesh map. Not the name, an area's name, being
 *                           active or not, nor the reference die-line, which only sits beside the design for comparison
 *                           and goes into no exported file. A design's files are current while the print version they
 *                           were drawn on is the template's
 * @param material           the material the model is made of: its base decides how white is counted and whether light
 *                           colours are warned about; never null (a code the catalogue does not know reads as
 *                           {@link PrintMaterialFacts#unknown})
 */
public record PrintConfig(UUID templateId, UUID productId, UUID variantId, String sku, String code, String name,
                          int minDpi, List<String> allowedFileFormats, int maxFileSizeMb,
                          List<String> allowedFontCodes, boolean active, ProductModel model,
                          List<PrintArea> printAreas, String referenceFileKey, String referenceFileName,
                          long version, TemplateModel3d model3d, long printVersion, PrintMaterialFacts material) {

    public PrintConfig {
        allowedFileFormats = List.copyOf(allowedFileFormats);
        allowedFontCodes = allowedFontCodes == null ? null : List.copyOf(allowedFontCodes);
        printAreas = List.copyOf(printAreas);
        model3d = model3d == null ? TemplateModel3d.NONE : model3d;
        material = material != null ? material : PrintMaterialFacts.unknown(switch (model) {
            case CupModel cup -> cup.material();
            case BagModel bag -> bag.material();
            case null -> null;
        });
    }

    /** A template whose material is read later (the persistence mapper's callers fill it in). */
    @SuppressWarnings("java:S107") // one argument per component
    public PrintConfig(UUID templateId, UUID productId, UUID variantId, String sku, String code, String name,
                       int minDpi, List<String> allowedFileFormats, int maxFileSizeMb,
                       List<String> allowedFontCodes, boolean active, ProductModel model,
                       List<PrintArea> printAreas, String referenceFileKey, String referenceFileName,
                       long version, TemplateModel3d model3d, long printVersion) {
        this(templateId, productId, variantId, sku, code, name, minDpi, allowedFileFormats, maxFileSizeMb,
                allowedFontCodes, active, model, printAreas, referenceFileKey, referenceFileName, version, model3d,
                printVersion, null);
    }

    /** The same template, with the catalogue's facts of its material. */
    public PrintConfig withMaterial(PrintMaterialFacts facts) {
        return new PrintConfig(templateId, productId, variantId, sku, code, name, minDpi, allowedFileFormats,
                maxFileSizeMb, allowedFontCodes, active, model, printAreas, referenceFileKey, referenceFileName,
                version, model3d, printVersion, facts);
    }

    /** A template with no 3D model, its print version its version (as every template was until decision 1). */
    public PrintConfig(UUID templateId, UUID productId, UUID variantId, String sku, String code, String name,
                       int minDpi, List<String> allowedFileFormats, int maxFileSizeMb,
                       List<String> allowedFontCodes, boolean active, ProductModel model,
                       List<PrintArea> printAreas, String referenceFileKey, String referenceFileName, long version) {
        this(templateId, productId, variantId, sku, code, name, minDpi, allowedFileFormats, maxFileSizeMb,
                allowedFontCodes, active, model, printAreas, referenceFileKey, referenceFileName, version,
                TemplateModel3d.NONE, version, null);
    }

    /** The print area with {@code code}, or null when the template has none. */
    public PrintArea area(String code) {
        for (PrintArea area : printAreas) {
            if (area.code().equals(code)) {
                return area;
            }
        }
        return null;
    }
}
