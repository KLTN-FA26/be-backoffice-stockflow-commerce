package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A print material: the create form, and the edit form where code and shape are not sent (they never change) and
 * every field left out keeps the stored value (an empty {@code customerNote} clears it).
 */
@Schema(description = "A print material")
public record PrintMaterialRequest(
        @Schema(example = "kraft-black", description = "Create only: the model names it stock:<code>")
        String code,
        @Schema(example = "CUP", description = "Create only: CUP, BAG or BOX")
        String shape,
        @Schema(description = "Edit only: the version read")
        Long version,
        @Schema(example = "Giấy kraft đen")
        String name,
        @Schema(example = "DARK", description = "WHITE, DARK or OTHER; a change needs note")
        String tone,
        @Schema(description = "Shown to the customer in the studio; at most 300 characters")
        String customerNote,
        Integer sortOrder,
        @Schema(description = "Why, kept in the history; at most 500 characters; required to change tone")
        String note
) {
}
