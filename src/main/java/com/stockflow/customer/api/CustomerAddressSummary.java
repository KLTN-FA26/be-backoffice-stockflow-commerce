package com.stockflow.customer.api;

import com.stockflow.common.domain.GeoPoint;
import java.util.UUID;

public record CustomerAddressSummary(
        UUID addressId,
        UUID customerId,
        String type,
        String recipientName,
        String phone,
        String line1,
        String line2,
        String wardCode,
        String wardName,
        String provinceCode,
        String provinceName,
        String countryCode,
        String postalCode,
        boolean defaultAddress,
        long version,
        /** Where the address is on the map, or null (kltn-docs 18 BR-13). */
        GeoPoint geo
) {
    /** An address not placed on the map. */
    public CustomerAddressSummary(UUID addressId, UUID customerId, String type, String recipientName, String phone,
                                  String line1, String line2, String wardCode, String wardName, String provinceCode,
                                  String provinceName, String countryCode, String postalCode, boolean defaultAddress,
                                  long version) {
        this(addressId, customerId, type, recipientName, phone, line1, line2, wardCode, wardName, provinceCode,
                provinceName, countryCode, postalCode, defaultAddress, version, null);
    }
}
