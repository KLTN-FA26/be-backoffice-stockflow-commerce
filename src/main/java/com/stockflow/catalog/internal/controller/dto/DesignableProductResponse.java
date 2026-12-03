package com.stockflow.catalog.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/**
 * One group of {@code GET /api/v1/catalog/designable-products} (kltn-docs 13 §4.5, Q11): a product and its variants a
 * design may start on, grouped by the server so the chooser only shows them.
 */
public record DesignableProductResponse(UUID productId, String productName, String imageUrl,
                                        List<Variant> variants) {

    /** {@code slug}: the variant's storefront page; {@code templateCode}: what POST /designs/mine starts on. */
    public record Variant(UUID variantId, String sku, String slug, String name, String imageUrl,
                          String templateCode) {}
}
