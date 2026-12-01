package com.stockflow.customer.api;

import com.stockflow.common.domain.GeoPoint;
/** Vietnam's post-merger two-level address: province/city, then ward/commune/special zone. */
public record SaveAddressCommand(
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
        Long expectedVersion,
        /**
         * The point of the Goong suggestion the user picked, or null when the address was typed by hand (kltn-docs 18
         * BR-13). Taken as given: the server never geocodes the text, a blind lookup answers wrong places silently.
         */
        GeoPoint geo
) {
    /** An address not placed on the map. */
    public SaveAddressCommand(String type, String recipientName, String phone, String line1, String line2,
                              String wardCode, String wardName, String provinceCode, String provinceName,
                              String countryCode, String postalCode, boolean defaultAddress, Long expectedVersion) {
        this(type, recipientName, phone, line1, line2, wardCode, wardName, provinceCode, provinceName, countryCode,
                postalCode, defaultAddress, expectedVersion, null);
    }
}
