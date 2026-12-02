package com.stockflow.customer.api;

import com.stockflow.common.domain.GeoPoint;
import java.util.UUID;

/** Stable customer and address values to snapshot onto an order. */
public record CheckoutCustomer(
        UUID customerId,
        String fullName,
        String email,
        String phone,
        CheckoutAddress shippingAddress,
        CheckoutAddress billingAddress
) {
    public record CheckoutAddress(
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
            /** Where the address is on the map, or null (kltn-docs 18 BR-13); the order copies it (14 BR-24). */
            GeoPoint geo
    ) {
        /** An address not placed on the map. */
        public CheckoutAddress(String recipientName, String phone, String line1, String line2, String wardCode,
                               String wardName, String provinceCode, String provinceName, String countryCode,
                               String postalCode) {
            this(recipientName, phone, line1, line2, wardCode, wardName, provinceCode, provinceName, countryCode,
                    postalCode, null);
        }
    }
}
