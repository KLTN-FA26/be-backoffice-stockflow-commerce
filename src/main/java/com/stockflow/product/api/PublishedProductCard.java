package com.stockflow.product.api;

import java.util.List;

/**
 * What a storefront list card needs of one published product, read for a whole page in one go
 * ({@link ProductPublication#cards}); the card then needs no detail or gallery call of its own.
 *
 * @param primaryImageUrl the product's own image (ADR-0012), else the same public URL kind the gallery
 *                        returns for its variants' lead image: the primary published one, else the first;
 *                        null when it has neither
 * @param skus            the product's PUBLISHED variants, in display order (the ones the detail page sells)
 * @param kind            always CUSTOMIZABLE since 5-9 (kltn-docs 01 BR-19): printed to the customer's design
 */
public record PublishedProductCard(String primaryImageUrl, List<Sku> skus, ProductKind kind) {

    /** Every product is customizable (01 BR-19). */
    public PublishedProductCard(String primaryImageUrl, List<Sku> skus) {
        this(primaryImageUrl, skus, ProductKind.CUSTOMIZABLE);
    }

    public PublishedProductCard {
        kind = kind == null ? ProductKind.CUSTOMIZABLE : kind;
    }


    /** One sellable variant: its SKU code and its name (never a price or a stock figure). */
    public record Sku(String sku, String name) {}
}
