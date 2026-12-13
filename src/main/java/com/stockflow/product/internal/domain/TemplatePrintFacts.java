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
 */
public record TemplatePrintFacts(UUID templateId, UUID variantId, PrintShape shape, String material,
                                 boolean blackOnly) {

    public TemplatePrintFacts {
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(variantId, "variantId");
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
        return new TemplatePrintFacts(templateId, variantId, shape, material, "BLACK_ONLY".equals(printColor));
    }
}
