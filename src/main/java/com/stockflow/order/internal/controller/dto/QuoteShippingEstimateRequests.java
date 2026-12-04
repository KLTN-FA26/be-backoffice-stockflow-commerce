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

    @Schema(description = "Q3: cartons of a SKU on the quote, and how they go in the planned batches")
    public record BudgetLine(
            @Schema(example = "LY12OZ-0312345678-01") @NotBlank(message = "sku is required") @ValidSku String sku,
            @Min(value = 1, message = "cartons must be at least 1")
            @Max(value = 60000, message = "cartons must be at most 60000") int cartons,
            @Schema(description = "VC-10: one figure per planned batch, adding up to cartons; omit for the even split")
            @Size(min = 1, max = 20, message = "batchCartons has 1 to 20 figures")
            List<@NotNull(message = "a batch figure is required") @Min(value = 0, message = "a batch figure is not "
                    + "negative") Integer> batchCartons) {
    }

    /**
     * Q3 (shipping fee plan 2026-12-01, HOP-DONG-API §3.3): the shipping budget of an offer.
     *
     * @param quoteId    optional: the quote whose current revision the answer is stored for; absent stores nothing
     * @param customerId required with deliveryAddressId when no quote is named; with one, absent or the quote's
     */
    public record Budget(
            UUID quoteId,
            UUID customerId,
            @NotNull(message = "originWarehouseId is required") UUID originWarehouseId,
            UUID deliveryAddressId,
            @Size(max = 20, message = "deliveryProvinceCode is at most 20 characters") String deliveryProvinceCode,
            @NotNull(message = "plannedDeliveryBatches is required")
            @Min(value = 1, message = "plannedDeliveryBatches is 1 to 20")
            @Max(value = 20, message = "plannedDeliveryBatches is 1 to 20") Integer plannedDeliveryBatches,
            @NotEmpty(message = "at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid @NotNull BudgetLine> lines,
            @Schema(description = "Pricing plan 2026-12-03 section 2: the distance band Sales choose when there is no "
                    + "road distance (shippingFee.status NO_ORIGIN, NO_DESTINATION or UNAVAILABLE); omit to ask the "
                    + "distance", example = "B")
            @Size(max = 10, message = "distanceBandCode is at most 10 characters") String distanceBandCode) {

        public Budget(UUID quoteId, UUID customerId, UUID originWarehouseId, UUID deliveryAddressId,
                      String deliveryProvinceCode, Integer plannedDeliveryBatches, List<BudgetLine> lines) {
            this(quoteId, customerId, originWarehouseId, deliveryAddressId, deliveryProvinceCode,
                    plannedDeliveryBatches, lines, null);
        }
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
