package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** The vehicle budget parameters and their change log as the screen reads them (HOP-DONG-API §3.2 S1-S3). */
public final class FreightBudgetSettingResponses {

    private FreightBudgetSettingResponses() {
    }

    @Schema(name = "FreightBudgetSettingResponse", description = "The contingency (VC-4) and the overrun threshold "
            + "(VC-12) in force")
    public record FreightBudgetSettingResponse(
            BigDecimal contingencyPercent,
            BigDecimal overrunThresholdPercent,
            long version,
            @Schema(description = "When they last changed; null while they are the defaults", nullable = true)
            Instant updatedAt,
            @Schema(description = "Who changed them last; null while they are the defaults", nullable = true)
            String updatedByName) {
    }

    @Schema(name = "FreightBudgetSettingChangeResponse", description = "One logged change, newest first")
    public record FreightBudgetSettingChangeResponse(
            UUID id,
            Instant changedAt,
            UUID changedById,
            String changedByName,
            BigDecimal contingencyBefore,
            BigDecimal contingencyAfter,
            BigDecimal thresholdBefore,
            BigDecimal thresholdAfter,
            @Schema(nullable = true) String note) {
    }
}
