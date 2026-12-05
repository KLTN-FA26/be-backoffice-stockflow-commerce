package com.stockflow.warehouse.internal.controller.dto;

import com.stockflow.warehouse.internal.domain.MapUnit;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * {@code prefix} may be sent in lower case; it is stored upper-cased and never changes. The address is picked with Goong
 * and comes with its point (D146): without one the answer is 400 WAREHOUSE_ADDRESS_POINT_REQUIRED, and the address is
 * never changed afterwards.
 */
@Schema(description = "Register a warehouse with an empty map")
public record RegisterWarehouseRequest(
        @Schema(description = "Upper-cased. Starts every location code of the warehouse and never changes",
                example = "HCM")
        @NotBlank @Pattern(regexp = "[A-Za-z0-9]{1,10}") String prefix,
        @Schema(example = "Ho Chi Minh warehouse")
        @NotBlank @Size(max = 200) String name,
        @Schema(description = "The address text Goong gave for the point picked; set once, never changed")
        @NotBlank @Size(max = 500) String address,
        @Schema(description = "The address's point, picked with Goong (required, inside Vietnam)", example = "10.753")
        BigDecimal latitude,
        @Schema(example = "106.729") BigDecimal longitude,
        @Schema(description = "GOONG (a Goong suggestion picked) or PIN (the map pin dragged)", example = "GOONG")
        String geoSource,
        @Size(max = 500) String returnAddress,
        @Schema(description = "Only M (metres) for now; never changes", example = "M")
        @NotNull MapUnit mapUnit,
        @Schema(example = "60")
        @NotNull @Positive @Digits(integer = 7, fraction = 3) BigDecimal mapWidth,
        @Schema(example = "40")
        @NotNull @Positive @Digits(integer = 7, fraction = 3) BigDecimal mapHeight
) {
}
