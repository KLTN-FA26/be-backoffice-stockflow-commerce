package com.stockflow.customer.internal.controller.dto;

import java.math.BigDecimal;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.AssertTrue;
import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.stockflow.common.validation.VietnamPhone;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record SaveAddressRequest(
        @NotBlank @Pattern(regexp = "SHIPPING|BILLING") String type,
        @NotBlank @Size(max = 200) String recipientName,
        @NotBlank @VietnamPhone String phone,
        @NotBlank @Size(max = 255) String line1,
        @Size(max = 255) String line2,
        @NotBlank @Size(max = 20) String wardCode,
        @NotBlank @Size(max = 120) String wardName,
        @NotBlank @Size(max = 20) String provinceCode,
        @NotBlank @Size(max = 120) String provinceName,
        @NotBlank @Pattern(regexp = "VN", message = "only VN addresses are supported") String countryCode,
        @Size(max = 20) String postalCode,
        boolean defaultAddress,
        @PositiveOrZero Long version,
        /*
         * kltn-docs 18 BR-13: the point of the Goong suggestion the user picked (GOONG) or of the map pin the user
         * dragged (PIN, owner decision 2026-12-04), all three or none. Bounds as GeoPoint / ck_address_geo (Vietnam,
         * islands included).
         */
        @DecimalMin("6") @DecimalMax("24") BigDecimal latitude,
        @DecimalMin("102") @DecimalMax("118") BigDecimal longitude,
        @Schema(description = "GOONG (a Goong suggestion picked) or PIN (the map pin dragged)", nullable = true)
        @Pattern(regexp = "GOONG|PIN") String geoSource
) {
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
