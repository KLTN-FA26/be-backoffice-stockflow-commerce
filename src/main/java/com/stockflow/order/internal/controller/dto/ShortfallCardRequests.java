package com.stockflow.order.internal.controller.dto;

import com.stockflow.order.internal.domain.ShortfallCard;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/** What Sales send about a shortfall card (P7b; GT-43: only Sales choose, and carry the choice out at once). */
public final class ShortfallCardRequests {

    private ShortfallCardRequests() {
    }

    /**
     * Sales choose and carry the card out, on the version they read. {@code choice} is required on a SENT card (one of
     * its options); on an ANSWERED card (REDUCE by the threshold or past the day) it may be left out, or be that choice.
     * {@code targetBatchId}: required with MAKE_UP_WITH_NEXT_BATCH - the next batch still unreleased, as the option
     * names it - and only then.
     */
    @Schema(name = "ShortfallCardExecutionRequest")
    public record Execution(@NotNull(message = "version is required") Long version,
                            @Schema(nullable = true, description = "Required on a SENT card")
                            ShortfallCard.Choice choice,
                            @Schema(nullable = true, description = "With MAKE_UP_WITH_NEXT_BATCH only: the batch the "
                                    + "option names (options[].targetBatchId)") UUID targetBatchId) {
    }
}
