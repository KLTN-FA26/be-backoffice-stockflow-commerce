package com.stockflow.product.internal.controller.dto;

import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.TaxClass;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What the API returns for one product master row. */
@Schema(name = "Product", description = "Product master row")
public record ProductResponse(

        UUID productId,

        @Schema(example = "CUP-12OZ")
        String code,

        String name,

        UUID brandId,
        String brandName,

        @Schema(description = "The primary category")
        UUID categoryId,

        String shortDescription,
        String description,
        TaxClass taxClass,
        ProductKind kind,

        @Schema(example = "DRAFT")
        String status,

        Instant createdAt,
        String createdBy,
        Instant lastModifiedAt,
        String lastModifiedBy,

        @Schema(description = "When it was last published; kept while UNPUBLISHED, set again on republishing")
        Instant publishedAt,
        Instant discontinuedAt,

        @Schema(description = "Send it back when editing, discontinuing or deleting; "
                + "a product changed since answers 409 OPTIMISTIC_LOCK")
        long version,

        @Schema(description = "Why it was discontinued; set once DISCONTINUED")
        String discontinueReason,

        @Schema(description = "When it was unpublished; set while UNPUBLISHED (kltn-docs 01 §5, chốt lại 2026-12-04)")
        Instant unpublishedAt,

        @Schema(description = "Why it was unpublished; set while UNPUBLISHED")
        String unpublishReason,

        @Schema(description = "Products of the same brand and primary category whose name normalises to the same "
                + "key: a warning, never a refusal. Filled only by create (POST), update (PUT) and detail (GET one); "
                + "null on every other response, lists and the publish and unpublish answers included, "
                + "and and when the lookup itself failed. Ask GET /api/v1/products/duplicates to check again.")
        List<ProductMatchResponse> possibleDuplicates,

        @Schema(description = "The primary category's name, read with the row so a screen needs no category list; "
                + "null when the product has no primary category")
        String categoryName
) {
}
