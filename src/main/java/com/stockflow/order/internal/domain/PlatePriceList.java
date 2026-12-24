package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * One print method's plate prices, and the one place that says which of them a plate set takes: the row of its print
 * product type, else the general row, else none. Sets are priced from here at birth and when a price is saved, so the
 * two never disagree.
 */
public record PlatePriceList(List<PlatePrice> prices) {

    public PlatePriceList {
        prices = List.copyOf(prices);
    }

    /** @param printProductTypeId the set's type; null when it has none, or only an inactive one */
    public BigDecimal unitPriceOf(UUID printProductTypeId) {
        PlatePrice row = rowOf(printProductTypeId);
        return row == null ? null : row.unitPrice();
    }

    /**
     * Whether a save of the row for {@code savedTypeId} (null = the general row) is this set's business: the row it
     * takes is that one. A type's price leaves other types alone, and the general one leaves alone a type with a row of
     * its own. False when the row is gone again: a removed price changes no set.
     */
    public boolean takesRowOf(UUID savedTypeId, UUID printProductTypeId) {
        PlatePrice row = rowOf(printProductTypeId);
        return row != null && java.util.Objects.equals(row.printProductTypeId(), savedTypeId);
    }

    private PlatePrice rowOf(UUID typeId) {
        PlatePrice general = null;
        for (PlatePrice price : prices) {
            if (price.printProductTypeId() == null) {
                general = price;
            } else if (price.printProductTypeId().equals(typeId)) {
                return price;
            }
        }
        return general;
    }
}
