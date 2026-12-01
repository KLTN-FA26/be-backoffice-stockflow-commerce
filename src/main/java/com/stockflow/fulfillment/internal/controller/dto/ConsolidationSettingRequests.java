package com.stockflow.fulfillment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** What the System Admin sends to switch consolidation (HOP-DONG-API §3.2 S5; VC-13). */
public final class ConsolidationSettingRequests {

    private ConsolidationSettingRequests() {
    }

    @Schema(name = "ConsolidationSettingUpdateRequest", description = "Whether load plans created from now on may "
            + "combine customers or addresses, with the version read; a save that switches nothing writes nothing")
    public record Update(
            @Schema(description = "The version the screen read (optimistic lock)")
            @NotNull(message = "version is required") Long version,
            @Schema(description = "true: a plan may carry several customers or addresses; false: one customer to one "
                    + "address")
            @NotNull(message = "consolidationAllowed is required") Boolean consolidationAllowed,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }
}
