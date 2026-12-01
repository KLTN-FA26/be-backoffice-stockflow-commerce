package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/** What the Sales Manager sends to change the vehicle budget parameters (HOP-DONG-API §3.2 S2; VC-14). */
public final class FreightBudgetSettingRequests {

    private FreightBudgetSettingRequests() {
    }

    @Schema(name = "FreightBudgetSettingUpdateRequest", description = "The contingency and the overrun threshold, with "
            + "the version read; a save that changes neither writes nothing")
    public record Update(
            @Schema(description = "The version the screen read (optimistic lock)")
            @NotNull(message = "version is required") Long version,
            @Schema(description = "VC-4: percent added to the price of the vehicles, 0..100, at most 2 decimals")
            @NotNull(message = "contingencyPercent is required") @DecimalMin("0") @DecimalMax("100")
            @Digits(integer = 3, fraction = 2) BigDecimal contingencyPercent,
            @Schema(description = "VC-12: percent over a trip's budget from which a booking needs approval, 0..100, at "
                    + "most 2 decimals; 0 = every price at or above the budget")
            @NotNull(message = "overrunThresholdPercent is required") @DecimalMin("0") @DecimalMax("100")
            @Digits(integer = 3, fraction = 2) BigDecimal overrunThresholdPercent,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }
}
