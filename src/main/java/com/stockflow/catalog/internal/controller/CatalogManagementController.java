package com.stockflow.catalog.internal.controller;

import com.stockflow.catalog.internal.controller.dto.*;
import com.stockflow.catalog.internal.service.CatalogCommerceService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * A product's storefront listing in the back office: its SEO content and its publication. Existing publication URLs are
 * preserved. No price is set here: a variant's standard price is {@code /api/v1/catalog/standard-prices} (kltn-docs
 * 13 BR-04 as changed on 2026-11-26), a customer's own SKU is priced by the customer's internal price list
 * ({@code /api/v1/catalog/customer-prices}), and the storefront shows neither.
 *
 * <p>Reading the listing is {@code product-products:READ}; editing its slug and SEO is {@code catalog-listings:UPDATE}
 * ({@link CatalogListingsResourceDeclaration}), the Sales Manager's, not every product editor's; publishing and
 * unpublishing are {@code product-products:APPROVE}.</p>
 */
@RestController
@RequestMapping("/api/v1/products/{productId}")
class CatalogManagementController {
    private final CatalogCommerceService service;
    private final CatalogCommerceWebMapper mapper;

    CatalogManagementController(CatalogCommerceService service, CatalogCommerceWebMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @GetMapping("/ecommerce")
    @RequiresPermission(resource = "product-products", action = Action.READ)
    public ApiResponse<ListingResponse> get(@PathVariable UUID productId) {
        return ApiResponse.ok(mapper.toResponse(service.get(productId)));
    }

    @PutMapping("/ecommerce")
    @RequiresPermission(resource = CatalogListingsResourceDeclaration.CODE, action = Action.UPDATE)
    public ApiResponse<ListingResponse> edit(
            @PathVariable UUID productId, @Valid @RequestBody EditListingRequest r) {
        return ApiResponse.ok(
                mapper.toResponse(
                        service.edit(
                                productId,
                                r.revision(),
                                r.slug(),
                                r.seoTitle(),
                                r.seoDescription())));
    }

    @PostMapping("/publication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<Void> publish(@PathVariable UUID productId) {
        service.publish(productId);
        return ApiResponse.ok(null);
    }

    @PostMapping("/unpublication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<Void> unpublish(@PathVariable UUID productId) {
        service.unpublish(productId);
        return ApiResponse.ok(null);
    }

    /* ── A variant's storefront content and publication (kltn-docs 13 BR-18, BR-19; plan 2026-12-02 Q17) ───── */

    @GetMapping("/variants/{variantId}/ecommerce")
    @RequiresPermission(resource = "product-products", action = Action.READ)
    public ApiResponse<VariantListingResponse> variant(@PathVariable UUID productId, @PathVariable UUID variantId) {
        return ApiResponse.ok(variantResponse(service.variant(productId, variantId)));
    }

    @PutMapping("/variants/{variantId}/ecommerce")
    @RequiresPermission(resource = CatalogListingsResourceDeclaration.CODE, action = Action.UPDATE)
    public ApiResponse<VariantListingResponse> editVariant(@PathVariable UUID productId, @PathVariable UUID variantId,
                                                           @Valid @RequestBody EditVariantListingRequest r) {
        return ApiResponse.ok(variantResponse(service.editVariant(productId, variantId, r.version(), r.slug(),
                r.seoTitle(), r.seoDescription())));
    }

    @PostMapping("/variants/{variantId}/publication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<VariantListingResponse> publishVariant(@PathVariable UUID productId,
                                                              @PathVariable UUID variantId) {
        return ApiResponse.ok(variantResponse(service.publishVariant(productId, variantId)));
    }

    @PostMapping("/variants/{variantId}/unpublication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<VariantListingResponse> unpublishVariant(@PathVariable UUID productId,
                                                                @PathVariable UUID variantId) {
        return ApiResponse.ok(variantResponse(service.unpublishVariant(productId, variantId)));
    }

    private static VariantListingResponse variantResponse(com.stockflow.product.api.VariantCommerce v) {
        boolean published = v.publishedAt() != null;
        return new VariantListingResponse(v.productId(), v.variantId(), v.sku(), v.name(), v.status(),
                v.productStatus().name(), v.slug(), v.seoTitle(), v.seoDescription(), published, v.publishedAt(),
                v.publishedBy(),
                published && "ACTIVE".equals(v.status())
                        && v.productStatus() == com.stockflow.product.api.ProductStatus.PUBLISHED,
                v.firstPublishedAt() != null, v.version());
    }
}
