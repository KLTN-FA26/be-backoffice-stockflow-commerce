package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.validation.VietnamPhoneValidator;

/**
 * Immutable postal values copied at checkout so later profile edits cannot alter an order.
 *
 * <p>{@code geo} is the address's point on the map when the address book had one, else null (kltn-docs 14 BR-24); an
 * address change replaces it with the new address's (17 BR-32). Booking an API carrier sends it with the text (09
 * BR-29). It is part of the value: a change of point alone is a change of address, which the label lock refuses.</p>
 */
public record OrderAddressSnapshot(
        String recipientName, String phone, String line1, String line2,
        String wardCode, String wardName, String provinceCode, String provinceName,
        String countryCode, String postalCode, GeoPoint geo
) {
    /** An address not placed on the map. */
    public OrderAddressSnapshot(String recipientName, String phone, String line1, String line2, String wardCode,
                                String wardName, String provinceCode, String provinceName, String countryCode,
                                String postalCode) {
        this(recipientName, phone, line1, line2, wardCode, wardName, provinceCode, provinceName, countryCode,
                postalCode, null);
    }

    public OrderAddressSnapshot {
        recipientName = required(recipientName, "recipientName");
        phone = VietnamPhoneValidator.normalise(required(phone, "phone"));
        line1 = required(line1, "line1");
        wardCode = required(wardCode, "wardCode");
        wardName = required(wardName, "wardName");
        provinceCode = required(provinceCode, "provinceCode");
        provinceName = required(provinceName, "provinceName");
        countryCode = required(countryCode, "countryCode").toUpperCase(java.util.Locale.ROOT);
        if (!"VN".equals(countryCode)) throw new IllegalArgumentException("Only VN addresses are supported");
        line2 = optional(line2);
        postalCode = optional(postalCode);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }

    private static String optional(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
