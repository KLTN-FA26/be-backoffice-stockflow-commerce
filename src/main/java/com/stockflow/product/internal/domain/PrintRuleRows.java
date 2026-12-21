package com.stockflow.product.internal.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The rows of the print configuration as the history keeps them ({@code print_rule_changes.before} / {@code after}):
 * the API's field names (camelCase), enumerations by name, ids as text, lengths as stored (scale 2). Two snapshots are
 * equal exactly when the row did not change, which is how a save that changes nothing writes no history.
 */
public final class PrintRuleRows {

    private PrintRuleRows() {
    }

    /** The method's own row, without its cells (each cell is its own {@code MATRIX_CELL} row). */
    public static Map<String, Object> of(PrintMethod method) {
        PrintMethodSpec s = method.spec();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", method.code());
        row.put("name", s.name());
        row.put("inkMode", s.inkMode().name());
        row.put("maxColours", s.maxColours());
        row.put("whiteInk", s.whiteInk());
        row.put("whiteCounts", s.whiteCounts());
        row.put("whiteUnderbase", s.whiteUnderbase());
        row.put("toneMode", s.toneMode().name());
        row.put("minLineMm", s.minLineMm());
        row.put("minTextPt", s.minTextPt());
        row.put("minReverseLineMm", s.minReverseLineMm());
        row.put("minReverseTextPt", s.minReverseTextPt());
        row.put("specialInks", s.specialInks());
        row.put("overLimitPolicy", s.overLimitPolicy().name());
        row.put("taperedCupArtwork", s.taperedCupArtwork().name());
        row.put("customerNote", s.customerNote());
        row.put("sortOrder", s.sortOrder());
        row.put("minOrderQuantity", s.minOrderQuantity());
        row.put("leadTimeDays", s.leadTimeDays());
        row.put("plateReuse", s.plateLife().reuse().name());
        row.put("plateIdleMonths", s.plateLife().idleMonths());
        row.put("plateLifeUnits", s.plateLife().lifeUnits());
        row.put("status", method.status().name());
        return row;
    }

    public static Map<String, Object> of(PrintMethod method, PrintMethodRule cell) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("printMethodId", method.id().toString());
        row.put("printProductTypeId", cell.printProductTypeId().toString());
        row.put("shape", cell.shape().name());
        row.put("printLayout", cell.layout().name());
        values(row, cell.values());
        return row;
    }

    public static Map<String, Object> of(PrintProductType type) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", type.code());
        row.put("name", type.name());
        row.put("shape", type.shape().name());
        row.put("status", type.status().name());
        row.put("sortOrder", type.sortOrder());
        row.put("materials", type.materials().stream().sorted().toList());
        return row;
    }

    public static Map<String, Object> of(PrintMaterial material) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", material.code());
        row.put("name", material.name());
        row.put("shape", material.shape().name());
        row.put("tone", material.tone().name());
        row.put("customerNote", material.customerNote());
        row.put("status", material.status().name());
        row.put("sortOrder", material.sortOrder());
        return row;
    }

    public static Map<String, Object> of(PrintVariantRule rule) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("variantId", rule.variantId().toString());
        row.put("printMethodId", rule.printMethodId().toString());
        row.put("printLayout", rule.layout().name());
        row.put("allowed", rule.allowed());
        values(row, rule.values());
        row.put("reason", rule.reason());
        return row;
    }

    public static Map<String, Object> of(PrintVariantType choice) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("variantId", choice.variantId().toString());
        row.put("printProductTypeId", choice.printProductTypeId().toString());
        return row;
    }

    private static void values(Map<String, Object> row, PrintCellValues v) {
        row.put("maxColours", v.maxColours());
        row.put("frameWidthMm", v.frameWidthMm());
        row.put("frameHeightMm", v.frameHeightMm());
        row.put("seamMode", v.seamMode() == null ? null : v.seamMode().name());
        row.put("seamGapMm", v.seamGapMm());
        row.put("safeTopMm", v.safeTopMm());
        row.put("safeBottomMm", v.safeBottomMm());
        row.put("safeSideMm", v.safeSideMm());
        row.put("bleedMm", v.bleedMm());
    }
}
