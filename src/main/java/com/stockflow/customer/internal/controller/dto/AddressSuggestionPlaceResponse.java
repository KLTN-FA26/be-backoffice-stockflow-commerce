package com.stockflow.customer.internal.controller.dto;

import java.math.BigDecimal;

/**
 * The picked suggestion's address and point (kltn-docs 18 BR-13). The form saves the point with {@code geoSource}
 * {@code GOONG}. {@code provinceName} / {@code wardName} are Goong's names, not codes, and may be null: the form
 * pre-selects a province or ward only on an exact single match in its own list.
 */
public record AddressSuggestionPlaceResponse(String formattedAddress, BigDecimal lat, BigDecimal lng,
                                             String provinceName, String wardName) {
}
