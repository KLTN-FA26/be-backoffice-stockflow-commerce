package com.stockflow.catalog.internal.controller;

import com.stockflow.catalog.internal.controller.dto.*;
import com.stockflow.catalog.internal.service.CatalogCommerceService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * A product's publication and its variants' storefront pages in the back office. The product has no slug or SEO of its
 * own: a variant's page carries them (kltn-docs 13 chốt lại 2026-12-02, Q2). No price is set here: a variant's standard price is {@code /api/v1/catalog/standard-prices} (kltn-docs
 * 13 BR-04 as changed on 2026-11-26), a customer's own SKU is priced by the customer's internal price list
 * ({@code /api/v1/catalog/customer-prices}), and the storefront shows neither.
 *
 * <p>Reading a variant's page is {@code product-products:READ}; editing its slug and SEO is
 * {@code catalog-listings:UPDATE} ({@link CatalogListingsResourceDeclaration}), the Sales Manager's, not every product
 * editor's; publishing and unpublishing a product or a variant are {@code product-products:APPROVE}, the Sales
 * Manager's and the administrator's (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới).</p>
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

    @PostMapping("/publication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<ProductPublicationResponse> publish(@PathVariable UUID productId) {
        return ApiResponse.ok(new ProductPublicationResponse(service.publish(productId)));
    }

    @PostMapping("/unpublication")
    @RequiresPermission(resource = "product-products", action = Action.APPROVE)
    public ApiResponse<Void> unpublish(@PathVariable UUID productId,
                                       @Valid @RequestBody UnpublishProductRequest request) {
        service.unpublish(productId, request.reason());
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
        boolean published = "PUBLISHED".equals(v.status());
        return new VariantListingResponse(v.productId(), v.variantId(), v.sku(), v.name(), v.status(),
                v.productStatus().name(), v.slug(), v.seoTitle(), v.seoDescription(), published, v.publishedAt(),
                v.publishedBy(),
                published && v.productStatus() == com.stockflow.product.api.ProductStatus.PUBLISHED,
                v.firstPublishedAt() != null, v.version(), v.unpublishedCause());
    }
}
