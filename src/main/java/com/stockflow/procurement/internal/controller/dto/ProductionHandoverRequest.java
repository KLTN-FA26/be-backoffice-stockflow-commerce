package com.stockflow.procurement.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/** Finished cartons of a production order handed over to its warehouse, by production order line. */
public record ProductionHandoverRequest(
        @NotNull UUID productionOrderId,
        @NotEmpty @Size(max = 200) List<@Valid @NotNull Line> lines,
        @Size(max = 2000) String note
) {

    public record Line(@NotNull UUID productionOrderLineId, @NotNull @Min(1) Integer cartons) {
    }
}
