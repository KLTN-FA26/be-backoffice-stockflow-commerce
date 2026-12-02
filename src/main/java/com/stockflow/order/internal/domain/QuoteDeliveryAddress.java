package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Where a quote's goods are to be delivered, as Sales chose it from the customer's address book (VC-7; HOP-DONG-API
 * §1.7): a snapshot, taken when chosen. The snapshot - not the book - is what the customer sees and accepts (VC-8:
 * accepting is agreeing to the address) and what the order is delivered to, so a customer later editing or deleting
 * the book entry moves nothing already offered.
 *
 * <p>A recipient, a phone and a ward are required (O-22): the order the quote becomes needs them
 * ({@code OrderAddressSnapshot}), and the carrier needs them to price the route. The same rule is
 * {@code ck_quote_delivery_address}.</p>
 *
 * @param addressId the book entry it was taken from; null once that entry was deleted (the snapshot stays)
 * @param geo       the point the book kept (Goong, 18 BR-13); null when never placed on the map
 */
public record QuoteDeliveryAddress(UUID addressId, String recipientName, String phone, String line1, String line2,
                                   String wardCode, String wardName, String provinceCode, String provinceName,
                                   String countryCode, String postalCode, GeoPoint geo) {

    public QuoteDeliveryAddress {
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
            throw new BusinessException(ErrorCode.QUOTE_DELIVERY_ADDRESS_INCOMPLETE,
                    "The delivery address needs a recipient, a phone number, a street line, a ward and a province")
                    .localized("refusal.quote.deliveryAddressIncomplete");
        }
        if (recipientName.length() > 200 || phone.length() > 32 || line1.length() > 255
                || line2 != null && line2.length() > 255 || wardCode.length() > 20 || wardName.length() > 120
                || provinceCode.length() > Quote.Offer.MAX_PROVINCE_CODE
                || provinceName.length() > Quote.Offer.MAX_PROVINCE_NAME || countryCode.length() > 2
                || postalCode != null && postalCode.length() > 20) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A field of the delivery address is too long",
                    java.util.List.of(com.stockflow.common.api.FieldError.localized("deliveryAddressId",
                            "a field of the address is longer than a quote keeps", null,
                            "refusal.quote.deliveryAddressTooLong")))
                    .localized("refusal.quote.deliveryAddressTooLong");
        }
    }

    /** The same snapshot, no longer tied to its book entry (the entry was deleted). */
    public QuoteDeliveryAddress withoutBookEntry() {
        return new QuoteDeliveryAddress(null, recipientName, phone, line1, line2, wardCode, wardName, provinceCode,
                provinceName, countryCode, postalCode, geo);
    }

    /** One line as a carrier reads it, the shape the booking route builds: {@code line1, line2, ward, province}. */
    public String addressLine() {
        return Stream.of(line1, line2, wardName, provinceName).filter(part -> part != null && !part.isBlank())
                .collect(Collectors.joining(", "));
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
