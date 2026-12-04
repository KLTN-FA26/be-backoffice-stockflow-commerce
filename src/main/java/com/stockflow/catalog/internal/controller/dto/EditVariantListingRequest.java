package com.stockflow.catalog.internal.controller.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** A variant's slug and SEO, read at {@code version} (kltn-docs 13 BR-18): the slug is normalised, as a product's was. */
public record EditVariantListingRequest(
        @NotNull @Min(0) Long version,
        @NotBlank @Size(max = 300) String slug,
        @Size(max = 255) String seoTitle,
        @Size(max = 5000) String seoDescription) {}
