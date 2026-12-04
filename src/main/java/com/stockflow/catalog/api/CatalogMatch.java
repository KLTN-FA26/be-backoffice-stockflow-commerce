package com.stockflow.catalog.api;

import java.util.List;

/**
 * One variant on the storefront found by {@link CatalogSearch} (kltn-docs 13 chốt lại 2026-12-02: the storefront shows
 * variants, not products).
 *
 * @param title    "Product · variant", as its card reads
 * @param slug     the variant page's storefront address
 * @param variants its SKU, with its title as the name: always one
 */
public record CatalogMatch(String title, String slug, List<Variant> variants) {

    public CatalogMatch {
        variants = List.copyOf(variants);
    }

    public record Variant(String sku, String name) {
    }
}
