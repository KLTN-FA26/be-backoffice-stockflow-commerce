package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * The inputs a whole-plan preview calculates with (XEP-THU): the fields and limits of {@link LoadPlanInputsRequest}
 * without its {@code expectedVersion}, which the preview request carries once. Shipments (whole, LP-5), vehicle types,
 * the selection mode (null keeps the plan's) and, for PRIORITY_FILL, the order lines ticked as filler cargo (null keeps
 * the plan's). Nothing is saved until the preview is accepted.
 */
public record LoadPlanPreviewInputs(@Size(max = 200) List<@NotNull UUID> shipmentIds,
                                    @NotNull @Size(max = 50) List<@NotNull UUID> vehicleTypeIds,
                                    @Size(max = 24) String selectionMode,
                                    @Size(max = 3000) List<@NotNull UUID> fillOrderLineIds) {
}
