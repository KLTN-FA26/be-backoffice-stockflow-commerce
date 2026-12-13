package com.stockflow.product.internal.domain;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What the effective print rule needs to know of a customization template (data design d step 1): its variant, the
 * shape and material of its model, and whether it prints black only.
 *
 * @param shape     the model's shape ({@link PrintShape#ofKind}), or null for a template with no model or a model of
 *                  no print shape
 * @param material  the model's material code, or null
 * @param blackOnly {@code print_color = 'BLACK_ONLY'}
 * @param band      the printable band of a cup model, which the frames must fit ({@link PrintCellValues#bandProblem});
 *                  null for a bag, and for a model whose measures are not all there
 */
public record TemplatePrintFacts(UUID templateId, UUID variantId, PrintShape shape, String material,
                                 boolean blackOnly, Band band) {

    /**
     * A cup's printable band where the frames sit.
     *
     * @param circumferenceMm round the cup at the middle of the band (a tapered cup is wider at the rim)
     * @param heightMm        the band's height along the wall
     */
    public record Band(double circumferenceMm, double heightMm) {
    }

    public TemplatePrintFacts {
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(variantId, "variantId");
    }

    /** Without a band: no frame is measured against the model. */
    public TemplatePrintFacts(UUID templateId, UUID variantId, PrintShape shape, String material, boolean blackOnly) {
        this(templateId, variantId, shape, material, blackOnly, null);
    }

    /**
     * From the stored row: {@code model_params_json} carries {@code kind} and {@code material}, and
     * {@code print_color} is {@code FULL_COLOR} or {@code BLACK_ONLY}.
     */
    public static TemplatePrintFacts of(UUID templateId, UUID variantId, Map<String, Object> modelParams,
                                        String printColor) {
        PrintShape shape = null;
        String material = null;
        if (modelParams != null) {
            Object kind = modelParams.get("kind");
            shape = kind instanceof String k ? PrintShape.ofKind(k).orElse(null) : null;
            Object m = modelParams.get("material");
            material = m instanceof String s ? s : null;
        }
        return new TemplatePrintFacts(templateId, variantId, shape, material, "BLACK_ONLY".equals(printColor),
                shape == PrintShape.CUP ? band(modelParams) : null);
    }

    /**
     * The band of a cup model, from the same measures and arithmetic as its print area ({@link CupGeometry}): the band
     * runs along the wall from {@code bandTopOffsetMm} below the rim to {@code bandBottomOffsetMm} above the base; its
     * middle circumference is the wall's at half-way between. Null when a measure is missing or leaves no band - the
     * template's own validation refuses such a model, so this only keeps a stray row from failing every reader.
     */
    static Band band(Map<String, Object> modelParams) {
        Double top = number(modelParams, "topDiameterMm");
        Double bottom = number(modelParams, "bottomDiameterMm");
        Double height = number(modelParams, "heightMm");
        Double offsetTop = number(modelParams, "bandTopOffsetMm");
        Double offsetBottom = number(modelParams, "bandBottomOffsetMm");
        if (top == null || bottom == null || height == null) {
            return null;
        }
        double fromRim = offsetTop == null ? 0 : offsetTop;
        double fromBase = offsetBottom == null ? 0 : offsetBottom;
        double slant = Math.hypot(height, (top - bottom) / 2);
        double bandHeight = slant - fromRim - fromBase;
        if (slant <= 0 || bandHeight <= 0) {
            return null;
        }
        double middle = (fromRim + slant - fromBase) / 2;
        double radius = top / 2 - (top - bottom) / 2 * middle / slant;
        return new Band(2 * Math.PI * radius, bandHeight);
    }

    private static Double number(Map<String, Object> params, String key) {
        return params.get(key) instanceof Number n ? n.doubleValue() : null;
    }
}
