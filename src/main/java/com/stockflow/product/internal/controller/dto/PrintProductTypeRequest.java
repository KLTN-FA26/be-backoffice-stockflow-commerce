package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * A print product type: the create form, and the edit form where code and shape are not sent (they never change) and
 * every field left out keeps the stored value.
 */
@Schema(description = "A print product type")
public record PrintProductTypeRequest(
        @Schema(example = "CUP_PAPER_WHITE", description = "Create only")
        String code,
        @Schema(example = "CUP", description = "Create only: CUP, BAG or BOX")
        String shape,
        @Schema(description = "Edit only: the version read")
        Long version,
        @Schema(example = "Ly giấy trắng")
        String name,
        Integer sortOrder,
        @Schema(description = "The model materials matched automatically, e.g. paper-white")
        List<String> materials,
        @Schema(description = "Why, kept in the history; at most 500 characters")
        String note
) {
}
