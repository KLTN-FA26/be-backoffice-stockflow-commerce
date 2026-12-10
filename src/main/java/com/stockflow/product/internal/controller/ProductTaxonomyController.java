package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.internal.controller.dto.BrandResponse;
import com.stockflow.product.internal.controller.dto.CreateBrandRequest;
import com.stockflow.product.internal.controller.dto.UpdateBrandRequest;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Brands — the reference data a product points at. Read with the product resource ({@code product-products:READ}),
 * because every product form shows them; written with a resource of its own, {@code product-taxonomy}
 * (V20270130000100): the Sales Manager keeps the shared reference data (role screens, KE-HOACH §2.5, QUYET-DINH F3).
 * Categories are gone (kltn-docs open-questions A12, 2026-12-10).
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Brands", description = "Product reference data")
@PermissionResource(
        code = ProductResources.TAXONOMY,
        group = "Product",
        label = "Brands",
        route = "/taxonomy",
        apiPath = "/api/v1",
        actions = {Action.CREATE, Action.UPDATE})
class ProductTaxonomyController {

    private final ProductTaxonomyService taxonomy;
    private final ProductAdminWebMapper mapper;

    ProductTaxonomyController(ProductTaxonomyService taxonomy, ProductAdminWebMapper mapper) {
        this.taxonomy = taxonomy;
        this.mapper = mapper;
    }

    @GetMapping("/brands")
    @RequiresPermission(resource = ProductResources.PRODUCTS, action = Action.READ)
    public ApiResponse<PageResponse<BrandResponse>> brands(@RequestParam(name = "q", required = false) String search,
                                                           @RequestParam(required = false) Boolean active,
                                                           @RequestParam(defaultValue = "0") int page,
                                                           @RequestParam(required = false) Integer size,
                                                           @RequestParam(required = false) String sort) {
        return ApiResponse.ok(taxonomy.brands(search, active, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort)
                .map(mapper::toResponse));
    }

    @GetMapping("/brands/{brandId}")
    @RequiresPermission(resource = ProductResources.PRODUCTS, action = Action.READ)
    public ApiResponse<BrandResponse> brand(@PathVariable UUID brandId) {
        return ApiResponse.ok(mapper.toResponse(taxonomy.brand(brandId)));
    }

    @PostMapping("/brands")
    @ResponseStatus(HttpStatus.CREATED)
    @RequiresPermission(resource = ProductResources.TAXONOMY, action = Action.CREATE)
    public ApiResponse<BrandResponse> createBrand(@Valid @RequestBody CreateBrandRequest request) {
        return ApiResponse.ok(mapper.toResponse(taxonomy.createBrand(request.code(), request.name(), request.logoUrl())));
    }

    @PutMapping("/brands/{brandId}")
    @RequiresPermission(resource = ProductResources.TAXONOMY, action = Action.UPDATE)
    public ApiResponse<BrandResponse> updateBrand(@PathVariable UUID brandId,
                                                  @Valid @RequestBody UpdateBrandRequest request) {
        return ApiResponse.ok(mapper.toResponse(
                taxonomy.updateBrand(brandId, request.name(), request.logoUrl(), request.active())));
    }
}
