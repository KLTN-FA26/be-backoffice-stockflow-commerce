package com.stockflow.catalog.internal.controller;

import com.stockflow.catalog.internal.controller.dto.CatalogCustomizationResponse;
import com.stockflow.catalog.internal.controller.dto.CatalogGalleryResponse;
import com.stockflow.catalog.internal.controller.dto.CatalogFacts;
import com.stockflow.catalog.internal.controller.dto.CatalogVariantCardResponse;
import com.stockflow.catalog.internal.controller.dto.CatalogVariantResponse;
import com.stockflow.catalog.internal.controller.dto.VariantPrintOptionResponse;
import com.stockflow.catalog.internal.service.CatalogVariantService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.product.api.StorefrontProduct;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * The storefront by variant (kltn-docs 13 chốt lại 2026-12-02, BR-19): each card and page is one variant marked for
 * the storefront. No-store: what is on the storefront follows publication live.
 *
 * <p>Guests read the pages too (owner decision 2027-01-02; {@code permitAll} for GET in the security configuration):
 * no price, no stock and no customer's own SKU is on them. Only {@code customization} needs a sign-in, because it links
 * to the template's 3D file; a guest reads {@code print-options} instead. The open endpoints are rate-limited with
 * {@code Key.USER}, which is the address for a guest and the account once signed in, so that colleagues behind one
 * office address do not share a guest's budget.</p>
 */
@RestController
@RequestMapping("/api/v1/catalog/variants")
class StorefrontVariantController {

    /** Per endpoint and minute: each call reaches the database. */
    private static final int GUEST_LIMIT = 120;

    private final CatalogVariantService variants;
    private final CatalogCommerceWebMapper mapper;
    private final CatalogCustomizationWebMapper customizationMapper;

    StorefrontVariantController(CatalogVariantService variants, CatalogCommerceWebMapper mapper,
                                CatalogCustomizationWebMapper customizationMapper) {
        this.variants = variants;
        this.mapper = mapper;
        this.customizationMapper = customizationMapper;
    }

    @GetMapping
    @Operation(summary = "List or search the variants on the storefront",
            description = "sort: relevance (default with q), newest (default without) or title.")
    @RateLimit(limit = GUEST_LIMIT, perSeconds = 60, key = RateLimit.Key.USER)
    public ResponseEntity<ApiResponse<PageResponse<CatalogVariantCardResponse>>> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                variants.search(q, sort, page, size).map(StorefrontVariantController::card)));
    }

    @GetMapping("/{slug}")
    @Operation(summary = "A variant's page: the variant, its product's facts and its siblings on the storefront")
    @RateLimit(limit = GUEST_LIMIT, perSeconds = 60, key = RateLimit.Key.USER)
    public ResponseEntity<ApiResponse<CatalogVariantResponse>> detail(@PathVariable String slug) {
        var v = variants.detail(slug);
        var page = v.page();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(new CatalogVariantResponse(
                v.variant().variantId(), v.entry().productId(), v.entry().sku(), v.entry().slug(), v.entry().title(),
                v.productName(), v.variant().descriptionHtml(), v.variant().ownDescription(), v.entry().seoTitle(),
                v.entry().seoDescription(), options(v.variant()),
                page.brand() == null ? null : new CatalogFacts.Brand(page.brand().id(), page.brand().name(),
                        page.brand().slug(), page.brand().logoUrl()),
                v.variant().attributes().stream().map(a -> new CatalogFacts.Attribute(a.code(), a.name(),
                        a.dataType(), a.unit(), a.values(), a.text(), a.number(), a.bool())).toList(),
                v.siblings().stream().map(s -> new CatalogVariantResponse.Sibling(s.variant().variantId(),
                        s.entry().sku(), s.entry().slug(), s.variant().name(), options(s.variant()))).toList(),
                "/api/v1/catalog/variants/" + v.entry().slug() + "/gallery", v.kind())));
    }

    @GetMapping("/{slug}/alternatives")
    @Operation(summary = "The other variants of a slug's product on the storefront, for its \"no longer available\" "
            + "page (13 Q8); empty for an unknown slug or a product off the storefront, never 404")
    @RateLimit(limit = GUEST_LIMIT, perSeconds = 60, key = RateLimit.Key.USER)
    public ResponseEntity<ApiResponse<List<CatalogVariantCardResponse>>> alternatives(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                variants.alternatives(slug).stream().map(StorefrontVariantController::card).toList()));
    }

    @GetMapping("/{slug}/gallery")
    @RateLimit(limit = GUEST_LIMIT, perSeconds = 60, key = RateLimit.Key.USER)
    public ResponseEntity<ApiResponse<CatalogGalleryResponse>> gallery(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(mapper.toGalleryResponse(variants.gallery(slug))));
    }

    @GetMapping("/{slug}/print-options")
    @Operation(summary = "How the variant may be printed: method, layout, colours, minimum order, lead time; empty when "
            + "it offers nothing to choose")
    @RateLimit(limit = GUEST_LIMIT, perSeconds = 60, key = RateLimit.Key.USER)
    public ResponseEntity<ApiResponse<List<VariantPrintOptionResponse>>> printOptions(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                variants.printOptions(slug).stream().map(VariantPrintOptionResponse::of).toList()));
    }

    @GetMapping("/{slug}/customization")
    @Operation(summary = "The variant's customization templates; none when it has no active template (13 BR-14)")
    public ResponseEntity<ApiResponse<CatalogCustomizationResponse>> customization(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(customizationMapper.toResponse(variants.customization(slug))));
    }

    private static CatalogVariantCardResponse card(CatalogVariantService.Card c) {
        return new CatalogVariantCardResponse(c.variantId(), c.productId(), c.sku(), c.slug(), c.title(), c.seoTitle(),
                c.primaryImageUrl());
    }

    private static List<CatalogFacts.Option> options(StorefrontProduct.Variant variant) {
        return variant.options().stream().map(o -> new CatalogFacts.Option(o.axisCode(), o.axisName(),
                o.valueCode(), o.label())).toList();
    }
}
