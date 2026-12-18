package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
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

    @Schema(name = "PriceCheckLineRequest")
    public record LineRequest(
            @Schema(description = "A line of the pricing request") @NotNull UUID lineId,
            @Schema(description = "The price of one carton typed; null while none is", nullable = true)
            @DecimalMin("0") BigDecimal cartonPrice) {
    }

    @Schema(name = "PriceCheckRequest", description = "Quote rework 18/12: the lines of a pricing request being priced, "
            + "read against its own costs; nothing is saved")
    public record Request(@NotNull UUID pricingRequestId,
                          @Size(max = 100) List<@Valid @NotNull LineRequest> lines) {
    }
}
