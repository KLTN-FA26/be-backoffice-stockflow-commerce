package com.stockflow.warehouse.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * The one-time address of a warehouse registered before D146 with no point: the text and the point picked with Goong.
 * A missing point answers 400 WAREHOUSE_ADDRESS_POINT_REQUIRED.
 */
@Schema(description = "Set, once, the address and point of a warehouse that has no point")
public record SetWarehouseAddressRequest(
        @NotBlank @Size(max = 500) String address,
        @Schema(description = "Picked with Goong, inside Vietnam", example = "10.753") BigDecimal latitude,
        @Schema(example = "106.729") BigDecimal longitude,
        @Schema(description = "GOONG (a Goong suggestion picked) or PIN (the map pin dragged)", example = "GOONG")
        String geoSource,
        @Schema(description = "The version from the last read; a stale one answers 409 OPTIMISTIC_LOCK")
        @PositiveOrZero long version
) {
}
