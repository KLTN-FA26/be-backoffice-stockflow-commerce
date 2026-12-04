package com.stockflow.customer.internal.controller.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record CustomerAddressResponse(
        UUID addressId, UUID customerId, String type, String recipientName, String phone,
        String line1, String line2, String wardCode, String wardName, String provinceCode,
        String provinceName, String countryCode, String postalCode, boolean defaultAddress,
        long version,
        /* kltn-docs 18 BR-13: all three null when the address is not placed on the map. */
        BigDecimal latitude, BigDecimal longitude, String geoSource
) {
}
