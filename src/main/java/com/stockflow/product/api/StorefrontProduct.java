package com.stockflow.product.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * What a storefront product page shows of a published product beyond its title and SEO (ADR-0013): the description as
 * HTML, the brand, the primary category, and the variants a customer is shown - each with its options, its own
 * description and its own descriptive attributes (kltn-docs 13 chốt lại 2026-12-04: what a variant says of itself is
 * its own, not its product's). Never a price or a stock figure (kltn-docs 13 BR-04, BR-11).
 *
 * @param descriptionHtml the product's description: HTML the server cleaned to its allow-list; null when none
 * @param brand           null when the product has none
 * @param category        the primary category; null when none
 * @param variants        the PUBLISHED variants, in display order
 */
public record StorefrontProduct(UUID productId, String descriptionHtml, Brand brand, Category category,
                                List<Variant> variants) {

    public StorefrontProduct {
        variants = List.copyOf(variants);
    }

    public record Brand(UUID id, String name, String slug, String logoUrl) {
    }

    public record Category(UUID id, String name, String slug) {
    }

    /**
     * One descriptive attribute and its value, as its data type holds it: {@code values} (the labels) for a choice,
     * {@code text}, {@code number} (in {@code unit}) or {@code bool}; the others are empty or null.
     */
    public record Attribute(String code, String name, String dataType, String unit, List<String> values, String text,
                            BigDecimal number, Boolean bool) {
        public Attribute {
            values = List.copyOf(values);
        }
    }

    /**
     * One PUBLISHED variant (quy cách).
     *
     * @param descriptionHtml the variant's own description, else the product's: what the page shows for it
     * @param ownDescription  whether {@code descriptionHtml} is the variant's own
     * @param attributes      the variant's values of its product's descriptive attributes, in their order; an
     *                        attribute the variant has no value for is left out
     */
    public record Variant(UUID variantId, String sku, String name, String descriptionHtml, boolean ownDescription,
                          List<Option> options, List<Attribute> attributes) {
        public Variant {
            options = List.copyOf(options);
            attributes = List.copyOf(attributes);
        }
    }

    /** One axis value of a variant, e.g. the axis "Dung tích" with the value "12oz". */
    public record Option(String axisCode, String axisName, String valueCode, String label) {
    }
}
