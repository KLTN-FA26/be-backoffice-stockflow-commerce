package com.stockflow.catalog.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * What publishing a product answers. Republishing an UNPUBLISHED product brings back the variants its unpublication
 * took down; one that no longer has a published image of its own stays UNPUBLISHED and is named here, for the back
 * office to list (kltn-docs 01 §5, open question G19). Empty on a first publication.
 */
public record ProductPublicationResponse(
        @Schema(description = "Variants taken down with the product that stay UNPUBLISHED: no published image of their own")
        List<UUID> variantsLeftUnpublished) {}
