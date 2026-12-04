package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * Calculate the whole plan without saving it (XEP-THU), decided on the version read. {@code inputs} left out: the plan
 * as it is; given: its shipments, vehicle types and mode are changed together with the layout - when the result is
 * saved, not before.
 */
public record LoadPlanPreviewRequest(@NotNull Long expectedVersion, @Valid LoadPlanPreviewInputs inputs) {
}
