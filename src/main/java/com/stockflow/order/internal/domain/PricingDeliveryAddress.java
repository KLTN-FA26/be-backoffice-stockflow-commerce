package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Locale;
import java.util.UUID;

/**
 * Where a pricing request's goods go, as Sales took it from the customer's address book when they confirmed the
 * request: a snapshot, the same fields a quote keeps ({@link QuoteDeliveryAddress}), because it is what the quote and
 * the order carry on - and what the freight in the unit cost was priced to. A recipient, a phone, a street, a ward and a
 * province are required, as the order's address snapshot requires them ({@code ck_pricing_request_address}).
 *
 * @param addressId the book entry it was taken from; null once that entry was deleted (the snapshot stays)
 * @param geo       the point the book kept; null when never placed on the map
 */
public record PricingDeliveryAddress(UUID addressId, String recipientName, String phone, String line1, String line2,
                                     String wardCode, String wardName, String provinceCode, String provinceName,
                                     String countryCode, String postalCode, GeoPoint geo) {

    public PricingDeliveryAddress {
        recipientName = clean(recipientName);
        phone = clean(phone);
        line1 = clean(line1);
        line2 = clean(line2);
        wardCode = clean(wardCode);
        wardName = clean(wardName);
        provinceCode = clean(provinceCode);
        provinceName = clean(provinceName);
        countryCode = clean(countryCode);
        postalCode = clean(postalCode);
        if (recipientName == null || phone == null || line1 == null || wardCode == null || wardName == null
                || provinceCode == null || provinceName == null || countryCode == null) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_ADDRESS_INVALID,
                    "The delivery address needs a recipient, a phone number, a street line, a ward and a province");
        }
        if (recipientName.length() > 200 || phone.length() > 32 || line1.length() > 255
                || line2 != null && line2.length() > 255 || wardCode.length() > 20 || wardName.length() > 120
                || provinceCode.length() > 20 || provinceName.length() > 120 || countryCode.length() > 2
                || postalCode != null && postalCode.length() > 20) {
            throw new BusinessException(ErrorCode.PRICING_REQUEST_ADDRESS_INVALID,
                    "A field of the delivery address is longer than a pricing request keeps");
        }
    }

    /** The same snapshot as a quote keeps it: what a quote drawn from the request is delivered to. */
    public QuoteDeliveryAddress toQuoteAddress() {
        return new QuoteDeliveryAddress(addressId, recipientName, phone, line1, line2, wardCode, wardName, provinceCode,
                provinceName, countryCode, postalCode, geo);
    }

    /**
     * What of the address prices the freight, normalised (lower case, single spaces): the street, the ward, the
     * province and the country. The recipient, the phone and the names of ward and province do not move a cost, so a
     * request differing only in them reuses the costs ({@link PricingFingerprint}).
     */
    String fingerprintPart() {
        return String.join("|", norm(line1), norm(line2), norm(wardCode), norm(provinceCode), norm(countryCode));
    }

    private static String norm(String value) {
        return value == null ? "" : value.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
