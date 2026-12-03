package com.stockflow.catalog.internal.controller.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The facts a variant's page shows of its product, and a variant's axis values (kltn-docs 13 §4.4, ADR-0013). No
 * price, no stock (13 BR-04, BR-11).
 */
public final class CatalogFacts {

    private CatalogFacts() {
    }

    public record Brand(UUID id, String name, String slug, String logoUrl) {}

    public record Category(UUID id, String name, String slug) {}

    /**
     * One descriptive attribute: {@code values} (labels) for a choice, else {@code text}, {@code number} (in
     * {@code unit}) or {@code bool}.
     */
    public record Attribute(String code, String name, String dataType, String unit, List<String> values,
                            String text, BigDecimal number, Boolean bool) {}

    /** One axis value of a variant, e.g. "Dung tích: 12oz". */
    public record Option(String axisCode, String axisName, String valueCode, String label) {}
}
