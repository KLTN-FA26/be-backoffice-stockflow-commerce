package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * What Sales send to the pricing requests (ADR-0021; THIET-KE k.2). Presence only: the carton counts' bounds and the
 * reason's are the domain's ({@code CostRequest}), and the tables' again.
 */
public final class CostRequestRequests {

    private CostRequestRequests() {
    }

    @Schema(name = "CostRequestAskRequest", description = "Ask the Accountant for a cost of a SKU")
    public record Ask(
            @Schema(description = "The customer SKU") @NotBlank(message = "sku is required") String sku,
            @Schema(description = "Carton counts to price, each 1 or more")
            @NotEmpty(message = "cartons is required") @Size(max = 20, message = "at most 20 carton counts")
            List<@NotNull(message = "cartons has an empty entry") Integer> cartons,
            @Schema(description = "The draft quote it is asked from", nullable = true) UUID quoteId) {
    }

    @Schema(name = "CostRequestCancelRequest", description = "Cancel a pricing request, saying why")
    public record Cancel(
            @Schema(description = "The version read") @NotNull(message = "version is required") Long version,
            @Schema(description = "Why, 1 to 500 characters") @NotBlank(message = "reason is required")
            @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }
}
