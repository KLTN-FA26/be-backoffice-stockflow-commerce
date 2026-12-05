package com.stockflow.product.api;
import java.util.List;
import java.util.UUID;
/**
 * Approved master data only; never contains private media keys or review metadata. {@code description} is the TEXT of
 * the product's description, tags gone (ADR-0013): the catalog indexes it for search. The HTML a product page shows is
 * {@link ProductPublication#storefront}'s.
 */
public record PublicationProduct(UUID productId, String name, String description, UUID categoryId,
        ProductStatus status, List<PublicationSku> skus, ProductKind kind) {
    /**
     * One PUBLISHED variant (kltn-docs 13 BR-19; 01 §5, chốt lại 2026-12-04): its id, SKU code and name, and its own page -
     * slug, SEO and the TEXT of its own description (null when it has none; the product's then stands in).
     */
    public record PublicationSku(UUID skuId, String sku, String name, String slug, String seoTitle,
                                 String seoDescription, String description) {
        public PublicationSku(UUID skuId, String sku, String name) {
            this(skuId, sku, name, null, null, null, null);
        }
    }
}
