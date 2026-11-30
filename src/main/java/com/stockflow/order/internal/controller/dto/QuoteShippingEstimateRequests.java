package com.stockflow.order.internal.controller.dto;

import com.stockflow.common.validation.ValidSku;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Request bodies of the Sales shipping estimate (HOP-DONG-API-2 SE1, SE2). The client sends SKUs and cartons only:
 * the cartons' sizes and weights are read from the catalogue, never taken from the request. A line carries at most 3000
 * cartons - no estimate places more (BE-2 review S2-1) - so no sum of the lines can wrap round past the cap.
 */
public final class QuoteShippingEstimateRequests {

    private QuoteShippingEstimateRequests() {
    }

    @Schema(description = "Cartons of a SKU on the quote being priced")
    public record Line(
            @Schema(example = "LY12OZ-0312345678-01") @NotBlank(message = "sku is required") @ValidSku String sku,
            @Min(value = 1, message = "cartons must be at least 1")
            @Max(value = 3000, message = "cartons must be at most 3000") int cartons) {
    }

    /** SE1: the lines' instant figures. */
    public record Totals(
            @NotEmpty(message = "at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid @NotNull Line> lines) {
    }

    /**
     * SE2: the vehicles.
     *
     * @param quoteId                optional: an existing quote, whose current revision the estimate is stored for;
     *                               absent (a quote being drawn up) stores nothing
     * @param plannedDeliveryBatches the batches the delivery is planned in, 1..20; absent: 1
     */
    public record Vehicles(
            UUID quoteId,
            @Min(value = 1, message = "plannedDeliveryBatches is 1 to 20")
            @Max(value = 20, message = "plannedDeliveryBatches is 1 to 20") Integer plannedDeliveryBatches,
            @NotEmpty(message = "at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid @NotNull Line> lines) {
    }
}
