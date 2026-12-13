package com.stockflow.design.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The effective print rule of a design's template for its print method and layout (design-3d-print data design d),
 * as {@code product :: api} {@link PrintMethods} merges it, with the fingerprint a rendered file records. One reader
 * for the submission (whose preflight applies it, {@code LayoutPreflight}), the files and the approval.
 */
@Component
class PrintRules {

    private final PrintMethods printMethods;
    private final ObjectMapper json;

    PrintRules(PrintMethods printMethods, ObjectMapper json) {
        this.printMethods = printMethods;
        this.json = json;
    }

    /**
     * An effective rule: the option {@code product} answered and the JSON a snapshot freezes of it - the fingerprint's
     * 23 values under their own names, plus the method's name and note, the product type and where each value came
     * from ({@code ck_design_snapshot_print_rule}; the same keys as {@code product.effective_print_rule}).
     */
    record Rule(PrintOption option, String json) {
        int maxColours() {
            return option.maxColours();
        }

        String fingerprint() {
            return option.fingerprint();
        }
    }

    /** The rule of {@code templateId} for the method and layout, or empty when it is not offered there. */
    Optional<Rule> effective(UUID templateId, String methodCode, String layout) {
        if (templateId == null || methodCode == null || layout == null) {
            return Optional.empty();
        }
        return printMethods.option(templateId, methodCode, layout).map(option -> new Rule(option, frozen(option)));
    }

    /**
     * Whether {@code code} names a print method, ACTIVE or not: a layout may keep a method its template stopped
     * offering (the submission refuses it), but one naming no method at all would only break the design's foreign key.
     */
    boolean methodExists(String code) {
        return code != null && printMethods.methodByCode(code).isPresent();
    }

    private String frozen(PrintOption o) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("methodCode", o.methodCode());
        rule.put("printLayout", o.printLayout());
        rule.put("inkMode", o.inkMode());
        rule.put("maxColours", o.maxColours());
        rule.put("whiteInk", o.whiteInk());
        rule.put("whiteCounts", o.whiteCounts());
        rule.put("whiteUnderbase", o.whiteUnderbase());
        rule.put("toneMode", o.toneMode());
        rule.put("minLineMm", o.minLineMm());
        rule.put("minTextPt", o.minTextPt());
        rule.put("minReverseLineMm", o.minReverseLineMm());
        rule.put("minReverseTextPt", o.minReverseTextPt());
        rule.put("specialInks", o.specialInks());
        rule.put("overLimitPolicy", o.overLimitPolicy());
        rule.put("taperedCupArtwork", o.taperedCupArtwork());
        rule.put("frameWidthMm", o.frameWidthMm());
        rule.put("frameHeightMm", o.frameHeightMm());
        rule.put("seamMode", o.seamMode());
        rule.put("seamGapMm", o.seamGapMm());
        rule.put("safeTopMm", o.safeTopMm());
        rule.put("safeBottomMm", o.safeBottomMm());
        rule.put("safeSideMm", o.safeSideMm());
        rule.put("bleedMm", o.bleedMm());
        rule.put("methodName", o.methodName());
        rule.put("customerNote", o.customerNote());
        rule.put("productTypeCode", o.productTypeCode());
        rule.put("productTypeName", o.productTypeName());
        rule.put("sources", o.sources());
        // A tree, not the map: the application's mapper leaves null map values out, and an absent value must stay
        // as a null key - the snapshot's check asks for every one of the 23 names.
        ObjectNode tree = json.createObjectNode();
        rule.forEach((name, value) -> tree.set(name, value == null ? NullNode.getInstance() : json.valueToTree(value)));
        try {
            return json.writeValueAsString(tree);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
