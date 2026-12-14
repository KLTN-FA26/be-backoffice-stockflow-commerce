package com.stockflow.design.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * What an approved design is printed with, as its snapshot froze it (owner item 8): read from the snapshot's own
 * columns and the frozen rule - the method's name as it was at approval, not as the catalogue says now - and the rule's
 * fingerprint from the snapshot's print file, which approval checked equal to the rule frozen with it. No catalogue
 * read, so a list pays nothing per row.
 */
final class ConfirmedPrints {

    private ConfirmedPrints() {
    }

    /**
     * @param printRule   {@code design_snapshot.print_rule}, the frozen rule; its {@code methodName} names the method,
     *                    else the code does
     * @param fingerprint {@code design_artifact.print_rule_fingerprint} of the snapshot's print file; null for a file
     *                    of the staff workflow or one rendered before fingerprints were recorded
     */
    static DesignWorkflowService.ConfirmedPrintView of(String methodCode, String layout, int colourCount,
                                                       int plateCount, String overLimitReason, String printRule,
                                                       String fingerprint, ObjectMapper json) {
        if (methodCode == null) {
            return null;
        }
        return new DesignWorkflowService.ConfirmedPrintView(methodCode, nameIn(printRule, json, methodCode), layout,
                colourCount, plateCount, overLimitReason, fingerprint);
    }

    private static String nameIn(String printRule, ObjectMapper json, String fallback) {
        if (printRule == null || printRule.isBlank()) {
            return fallback;
        }
        try {
            JsonNode name = json.readTree(printRule).path("methodName");
            return name.isTextual() && !name.asText().isBlank() ? name.asText() : fallback;
        } catch (JsonProcessingException unreadable) {
            // ck_design_snapshot_print_rule keeps it an object with every name: a row that is not shows the code.
            return fallback;
        }
    }
}
