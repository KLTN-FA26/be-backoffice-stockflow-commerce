package com.stockflow.fulfillment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One scan of a pick line: the carton's LPN (kltn-docs 07 §4.2 step 5, PICK-LPN-0303). Only the line's own LPN confirms
 * it - not the SKU, not a barcode, not another carton - and there is no quantity: the carton is taken whole (BR-04,
 * BR-10).
 *
 * <p>{@code locationCode} is no longer part of the confirmation: the bin is guidance only (the pick sheet and the route
 * still show it) and the line records its own location. The field stays on the record, optional, so a client that still
 * sends both scans is accepted and the contract shows it as deprecated; it is never validated and never stored.</p>
 */
public record ConfirmPickRequest(
        @Schema(description = "Deprecated and ignored: the bin is not scanned to confirm a pick (PICK-LPN-0303). Kept "
                + "so clients that still send it are accepted.", deprecated = true, nullable = true)
        @Size(max = 64) String locationCode,
        @Schema(description = "The LPN printed on the carton to take - the line's own carton", requiredMode =
                Schema.RequiredMode.REQUIRED)
        @NotBlank @Size(max = 30) String lpn) {
}
