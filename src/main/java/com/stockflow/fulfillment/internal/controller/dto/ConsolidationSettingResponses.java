package com.stockflow.fulfillment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/** The consolidation switch and its change log as the screen reads them (HOP-DONG-API §3.2 S4-S6). */
public final class ConsolidationSettingResponses {

    private ConsolidationSettingResponses() {
    }

    @Schema(name = "ConsolidationSettingResponse", description = "VC-13: whether load plans created now may combine "
            + "customers or addresses")
    public record ConsolidationSettingResponse(
            boolean consolidationAllowed,
            long version,
            @Schema(description = "When it last moved; null while it holds the default", nullable = true)
            Instant updatedAt,
            @Schema(description = "Who moved it last; null while it holds the default", nullable = true)
            String updatedByName) {
    }

    @Schema(name = "ConsolidationSettingChangeResponse", description = "One logged switch, newest first")
    public record ConsolidationSettingChangeResponse(
            UUID id,
            Instant changedAt,
            UUID changedById,
            String changedByName,
            boolean allowedBefore,
            boolean allowedAfter,
            @Schema(nullable = true) String note) {
    }
}
