package com.stockflow.catalog.internal.controller;

import com.stockflow.catalog.internal.controller.dto.DesignableProductResponse;
import com.stockflow.catalog.internal.service.CatalogVariantService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * What a customer may start a design on, grouped by product (kltn-docs 13 §4.5, 12 §4.7; owner decision Q11): the
 * "new design" chooser pages through it, the clone dialog reads one product's group with {@code productId}. Any
 * signed-in user, as the storefront.
 */
@RestController
@RequestMapping("/api/v1/catalog/designable-products")
class DesignableProductsController {

    private final CatalogVariantService variants;

    DesignableProductsController(CatalogVariantService variants) {
        this.variants = variants;
    }

    @GetMapping
    @Operation(summary = "Products with the variants a design may start on, paged by product (size at most 50)")
    public ResponseEntity<ApiResponse<PageResponse<DesignableProductResponse>>> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID productId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                variants.designable(q, productId, page, size).map(p -> new DesignableProductResponse(p.productId(),
                        p.productName(), p.imageUrl(), p.variants().stream()
                        .map(v -> new DesignableProductResponse.Variant(v.variantId(), v.sku(), v.slug(), v.name(),
                                v.imageUrl(), v.templateCode())).toList()))));
    }
}
