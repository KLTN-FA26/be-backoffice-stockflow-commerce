package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * What Sales send to check the floor and suggested price of the breaks they are typing (B2.3; KE-HOACH 3.6). Prices are
 * VND excl. VAT, per carton as Sales type them (D108).
 */
public final class PriceCheckRequests {

    private PriceCheckRequests() {
    }

    @Schema(name = "PriceCheckTierRequest")
    public record TierRequest(
            @Schema(description = "Where the break starts, in cartons") @NotNull @Min(1) Integer cartons,
            @Schema(description = "The price of one carton typed; null while none is", nullable = true)
            @DecimalMin("0") BigDecimal cartonPrice) {
    }

    @Schema(name = "PriceCheckLineRequest")
    public record LineRequest(
            @NotBlank String sku,
            @Schema(description = "The line's cartons: a line without tiers is read there") @NotNull @Min(1)
            Integer cartons,
            @Schema(description = "The price of one carton typed, for a line without tiers; null while none is",
                    nullable = true)
            @DecimalMin("0") BigDecimal cartonPrice,
            @Schema(description = "The breaks typed; empty or null reads one break at the line's cartons",
                    nullable = true)
            @Size(max = 20) List<@Valid @NotNull TierRequest> tiers) {
    }

    @Schema(name = "PriceCheckRequest", description = "A customer and the lines being priced; nothing is saved")
    public record Request(@NotNull UUID customerId, @NotEmpty @Size(max = 100) List<@Valid @NotNull LineRequest> lines) {
    }
}
