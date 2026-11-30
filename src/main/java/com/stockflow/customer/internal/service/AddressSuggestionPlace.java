package com.stockflow.customer.internal.service;

import java.math.BigDecimal;

/**
 * The address and point of the suggestion the person picked (kltn-docs 18 BR-13).
 *
 * <p>The province and ward are Goong's names, never our codes: the admin-unit list the forms choose from is not kept by
 * this server, so matching a name to a code is left to the form, which pre-selects only an exact single match and
 * otherwise lets the person choose as before. Either may be null.</p>
 */
public record AddressSuggestionPlace(String formattedAddress, BigDecimal latitude, BigDecimal longitude,
                                     String provinceName, String wardName) {
}
