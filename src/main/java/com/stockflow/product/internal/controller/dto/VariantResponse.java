package com.stockflow.product.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One catalogue variant (quy cách) of a product. {@code rotatable}: whether a carton of the variant may be turned,
 * for every SKU packed in it (owner decision Q9). It carries no inventory item id any more: a variant is never stocked
 * and has no item (V20270105000100) - only a customer's SKU an order named has one. {@code description}: the
 * variant's own description, the editor's HTML as cleaned by the server (ADR-0013); null shows the product's.
 */
public record VariantResponse(UUID variantId, UUID productId, String sku, String name, String status,
                              boolean defaultVariant, String attributeSignature, int position, Instant obsoletedAt,
                              long version, List<VariantOptionResponse> options, boolean rotatable,
                              String description,
                              @io.swagger.v3.oas.annotations.media.Schema(description = "The variant's storefront page")
                              String slug,
                              @io.swagger.v3.oas.annotations.media.Schema(description =
                                      "On the storefront since (kltn-docs 13 BR-19); set exactly while PUBLISHED")
                              java.time.Instant publishedAt,
                              @io.swagger.v3.oas.annotations.media.Schema(description =
                                      "Why it is UNPUBLISHED: PRODUCT (its product was unpublished; republishing the "
                                      + "product brings it back) or OWN (unpublished by hand); absent otherwise "
                                      + "(kltn-docs 01 §5, chốt lại 2026-12-04)")
                              String unpublishedCause) {
}
