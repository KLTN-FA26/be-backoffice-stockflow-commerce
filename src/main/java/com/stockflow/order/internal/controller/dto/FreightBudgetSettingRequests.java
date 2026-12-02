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

    @Schema(name = "FreightBudgetSettingUpdateRequest", description = "The contingency, with "
            + "the version read; a save that changes nothing writes nothing")
    public record Update(
            @Schema(description = "The version the screen read (optimistic lock)")
            @NotNull(message = "version is required") Long version,
            @Schema(description = "VC-4: percent added to the price of the vehicles, 0..100, at most 2 decimals")
            @NotNull(message = "contingencyPercent is required") @DecimalMin("0") @DecimalMax("100")
            @Digits(integer = 3, fraction = 2) BigDecimal contingencyPercent,
            @Schema(description = "Why, kept in the change log", nullable = true) @Size(max = 500) String note) {
    }
}
