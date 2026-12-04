package com.stockflow.catalog.internal.controller;

import com.stockflow.catalog.internal.controller.dto.*;
import com.stockflow.product.api.PublishedProductImage;

import org.springframework.stereotype.Component;

import java.util.List;

/** The storefront's gallery as the API sends it (a variant's, kltn-docs 13 chốt lại 2026-12-02). */
@Component
public class CatalogCommerceWebMapper {
    public CatalogGalleryResponse toGalleryResponse(List<PublishedProductImage> images) {
        return new CatalogGalleryResponse(
                images.stream()
                        .map(
                                m ->
                                        new CatalogGalleryResponse.Image(
                                                m.id(),
                                                m.variantId(),
                                                m.sku(),
                                                m.url(),
                                                m.altText(),
                                                m.sortOrder(),
                                                m.primary()))
                        .toList());
    }
}
