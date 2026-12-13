package com.stockflow.design.internal.service;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The effective print rule of a design's template for its print method and layout (design-3d-print data design d),
 * and the fingerprint a rendered file records. One reader for the submission, the files and the approval.
 */
@Component
class PrintRules {

    /** "Over the limit" refuses the design ({@code BLOCK}) or sends it to review with a flag ({@code REVIEW}). */
    static final String BLOCK = "BLOCK";

    private final DesignDraftJpaRepository drafts;

    PrintRules(DesignDraftJpaRepository drafts) {
        this.drafts = drafts;
    }

    /**
     * An effective rule: its JSON as {@code product.effective_print_rule} returned it (what a snapshot freezes) and
     * the values the server reads from it.
     */
    record Rule(String json, int maxColours, boolean whiteCounts, String overLimitPolicy) {
        boolean blocksOverLimit() {
            return BLOCK.equals(overLimitPolicy);
        }
    }

    /** The rule of {@code templateId} for the method and layout, or empty when it is not offered there. */
    Optional<Rule> effective(UUID templateId, String methodCode, String layout) {
        if (templateId == null || methodCode == null || layout == null) {
            return Optional.empty();
        }
        String json = drafts.effectivePrintRule(templateId, methodCode, layout);
        if (json == null) {
            return Optional.empty();
        }
        Map<?, ?> rule = (Map<?, ?>) CanonicalJson.parse(json);
        return Optional.of(new Rule(json, ((Number) rule.get("maxColours")).intValue(),
                Boolean.TRUE.equals(rule.get("whiteCounts")), (String) rule.get("overLimitPolicy")));
    }

    /** The fingerprint of {@code rule}: lower-case hex SHA-256 of its canonical string. */
    String fingerprint(Rule rule) {
        return drafts.printRuleFingerprint(rule.json());
    }
}
