package com.stockflow.product.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Read model of a product master row ({@code product.products}), for other modules and for the API.
 *
 * <p>Flat and immutable — handing out the {@code Product} aggregate would let a caller invoke
 * {@code updateDetails(...)} on it outside a transaction. {@code categoryId} is the product's primary
 * category; {@code brandName} is read alongside {@code brandId} so a list screen needs no second
 * call. {@code publishedAt} is when the product was last published; {@code discontinuedAt} once discontinued.</p>
 *
 * <p>There is no submitter or approver any more (kltn-docs 01 §4.4, chốt lại 2026-12-04, vòng đời mới): a product is
 * published directly.</p>
 *
 * <p>{@code version} (SCRUM-461) is what an edit, a discontinuation or a deletion quotes back; a product changed since
 * answers {@code OPTIMISTIC_LOCK}. {@code discontinueReason} is set once discontinued; {@code unpublishedAt} /
 * {@code unpublishReason} from the moment it is unpublished until it is published again (kept when an unpublished
 * product is discontinued).</p>
 *
 * <p>{@code categoryName} is the primary category's name, read with the row like {@code brandName}; null when the
 * product has no primary category.</p>
 */
public record ProductSummary(
        UUID productId,
        String code,
        String name,
        UUID brandId,
        String brandName,
        UUID categoryId,
        String shortDescription,
        String description,
        TaxClass taxClass,
        ProductKind kind,
        ProductStatus status,
        Instant createdAt,
        String createdBy,
        Instant lastModifiedAt,
        String lastModifiedBy,
        Instant publishedAt,
        Instant discontinuedAt,
        long version,
        String discontinueReason,
        Instant unpublishedAt,
        String unpublishReason,
        String categoryName
) {
}
