package com.stockflow.product.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;

/**
 * What saving a print method edit would change for customers, shown before "Save" (POST
 * /print-methods/{id}/impact). Nothing is written.
 */
@Schema(name = "PrintMethodImpact")
public record PrintMethodImpactResponse(
        UUID methodId,
        @Schema(description = "Active templates that would no longer offer the method in a layout they offer now")
        int templatesLosing,
        @Schema(description = "Active templates whose option of the method would change rule (fingerprint)")
        int templatesChanging,
        @Schema(description = "Active templates that would newly offer the method in a layout") int templatesGaining,
        int variantsLosing,
        int variantsChanging,
        int variantsGaining,
        @Schema(description = "Designs waiting for review on the method that the save may make stale - counted by "
                + "method, so an upper bound; 0 when no option is lost or changed; null while the design module does "
                + "not count them")
        Long pendingReviews,
        List<Template> templates) {

    @Schema(name = "PrintMethodImpactTemplate")
    public record Template(UUID templateId, String code, UUID variantId,
                           @Schema(description = "Layouts no longer offered") List<String> lost,
                           @Schema(description = "Layouts offered under another rule") List<String> changed,
                           @Schema(description = "Layouts newly offered") List<String> gained) {
    }
}
