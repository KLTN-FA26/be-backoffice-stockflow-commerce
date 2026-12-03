package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.controller.dto.VariantListItemResponse;
import com.stockflow.product.internal.domain.VariantStatus;
import com.stockflow.product.internal.service.VariantListingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The catalogue variants of every product, paginated and filterable - the back-office variant list (plan
 * 2026-12-02 §5.2.1). A product's own variants stay on {@code /api/v1/products/{productId}/variants}; a row here
 * carries its {@code productId}, so the detail is opened there; {@code /{variantId}} gives that row for one variant,
 * so the back-office can open a variant's page by its id alone. Same permission as reading a product's variants.
 * The handler is public so the permission proxy is certain to advise it.
 */
@RestController
@RequestMapping("/api/v1/variants")
@Tag(name = "Product variants", description = "Sellable SKUs of a product")
class VariantCatalogueController {

    private final VariantListingService listing;

    VariantCatalogueController(VariantListingService listing) {
        this.listing = listing;
    }

    @GetMapping
    @Operation(summary = "List the catalogue variants of every product, paginated and filterable",
            description = "q matches the SKU, the variant's name and the product's name or code; sku narrows by SKU "
                    + "alone. sort: sku, name, status, createdAt or lastModifiedAt, with ,asc or ,desc (e.g. sku,desc); "
                    + "default lastModifiedAt,desc.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.READ)
    public ApiResponse<PageResponse<VariantListItemResponse>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(name = "q", required = false) String search,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) List<VariantStatus> status,
            @RequestParam(required = false) UUID categoryId,
            @RequestParam(required = false) UUID brandId,
            @RequestParam(required = false) ProductKind kind,
            @RequestParam(required = false) String sort) {
        var criteria = new VariantListingService.VariantSearch(search, sku, productId, status, categoryId, brandId,
                kind);
        var found = listing.list(criteria, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort);
        return ApiResponse.ok(found.map(VariantCatalogueController::response));
    }

    @GetMapping("/{variantId}")
    @Operation(summary = "One catalogue variant with its product, by the variant's id alone")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.READ)
    public ApiResponse<VariantListItemResponse> get(@PathVariable UUID variantId) {
        return ApiResponse.ok(listing.find(variantId).map(VariantCatalogueController::response)
                .orElseThrow(() -> new BusinessException(ErrorCode.VARIANT_NOT_FOUND)));
    }

    private static VariantListItemResponse response(VariantListingService.VariantRow row) {
        ProductSummary p = row.product();
        return new VariantListItemResponse(row.variantId(), row.sku(), row.name(), row.status().name(),
                row.defaultVariant(), row.createdAt(), row.lastModifiedAt(),
                row.productId(),
                p == null ? null : p.code(),
                p == null ? null : p.name(),
                p == null ? null : p.status().name(),
                p == null || p.kind() == null ? null : p.kind().name(),
                p == null ? null : p.brandName(),
                p == null ? null : p.categoryName());
    }
}
