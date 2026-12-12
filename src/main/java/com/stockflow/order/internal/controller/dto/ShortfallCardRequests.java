package com.stockflow.order.internal.controller.dto;

import com.stockflow.order.internal.domain.ShortfallCard;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** What the customer and Sales send about a shortfall card (P7b). */
public final class ShortfallCardRequests {

    private ShortfallCardRequests() {
    }

    /** The customer's choice, on the version they read. */
    @Schema(name = "ShortfallCardChoiceRequest")
    public record Choice(@NotNull(message = "choice is required") ShortfallCard.Choice choice,
                         @NotNull(message = "version is required") Long version) {
    }

    /** Sales carry the choice out, on the version they read. */
    @Schema(name = "ShortfallCardExecutionRequest")
    public record Execution(@NotNull(message = "version is required") Long version) {
    }

    /** Sales reverse a reduction (TT-9): why, and the version of the card that made it. */
    @Schema(name = "OrderReductionReversalRequest")
    public record Reversal(@NotBlank(message = "reason is required") @Size(max = 1000) String reason,
                           @Schema(description = "The shortfall card's version")
                           @NotNull(message = "version is required") Long version) {
    }
}
