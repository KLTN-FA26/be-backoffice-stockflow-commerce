package com.stockflow.catalog.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/**
 * A variant's page (kltn-docs 13 §4.4, chốt lại 2026-12-02): the variant with the facts of the product it belongs to,
 * its own options, and the other variants of that product on the storefront to switch to. No price and no stock.
 *
 * @param descriptionHtml the variant's own description, else its product's
 * @param attributes      the variant's own descriptive values (13 chốt lại 2026-12-04), not its product's
 * @param siblings        every variant of the product on the storefront, this one included, in SKU order
 */
public record CatalogVariantResponse(UUID variantId, UUID productId, String sku, String slug, String title,
        String productName, String descriptionHtml, boolean ownDescription, String seoTitle, String seoDescription,
        List<CatalogFacts.Option> options, CatalogFacts.Brand brand,
        CatalogFacts.Category category, List<CatalogFacts.Attribute> attributes,
        List<Sibling> siblings, String galleryUrl, com.stockflow.product.api.ProductKind kind) {

    public record Sibling(UUID variantId, String sku, String slug, String name,
                          List<CatalogFacts.Option> options) {}
}
