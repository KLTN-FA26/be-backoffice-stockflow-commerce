package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.AssertTrue;
import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * An API_BOOKING carrier's pickup points, replaced whole (3-4; kltn-docs 09 BR-29, E24): one per warehouse.
 *
 * @param pickupPoints the full list; empty removes them all
 */
public record CarrierPickupPointsRequest(@NotNull @Size(max = 200) List<@Valid @NotNull PickupPoint> pickupPoints) {

    /**
     * Named {@code PickupPoint}, not {@code Point}: springdoc names a schema by the simple class name, and this one
     * overwrote the putaway trip's map point (issue #445).
     *
     * @param provinceCode our province code (as an order's address carries it): picks the service code, bounds the
     *                     drop-offs
     * @param address      the warehouse as the carrier reads it: "[số nhà] [đường], [phường], [quận], [thành phố]"
     * @param latitude     with {@code longitude} and {@code geoSource}: the point of the Goong suggestion picked for
     *                     the address (09 BR-29, 18 BR-13), all three or none; sent to the carrier with the text
     */
    public record PickupPoint(@NotNull UUID warehouseId, @NotNull @Size(max = 20) String provinceCode,
                        @NotNull @Size(max = 500) String address, @Size(max = 120) String contactName,
                        @Size(max = 32) String contactPhone,
                        @DecimalMin("6") @DecimalMax("24") BigDecimal latitude,
                        @DecimalMin("102") @DecimalMax("118") BigDecimal longitude,
                        @Pattern(regexp = "GOONG") String geoSource) {

        /** 18 BR-13: the point is whole or absent - a lone latitude is a client bug, refused as 400. */
        @JsonIgnore
        @Schema(hidden = true)
        @AssertTrue(message = "latitude, longitude and geoSource are all given or all left out")
        public boolean isGeoWhole() {
            boolean none = latitude == null && longitude == null && geoSource == null;
            boolean all = latitude != null && longitude != null && geoSource != null;
            return none || all;
        }
    }
}
