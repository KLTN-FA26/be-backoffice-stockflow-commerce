package com.stockflow.fulfillment.api;

/**
 * One carton that left on a shipment, as the pick that took it recorded it: its LPN, SKU, lot and the units picked in
 * it (a whole carton, team plan 4C-2).
 *
 * @param dispatchLocationCode the DISPATCH area the carton was brought to when it left stock - its pick task's
 *                             ({@code fulfillment.pick.dispatch_location_code}); where a carrier's return of it for a
 *                             reason Sales decide goes back to (WF-05, team decision 2026-12-02). Null when nothing
 *                             recorded one: such a return is refused rather than sent anywhere else
 */
public record ShippedCarton(String lpn, String sku, String lotNumber, int quantity, String dispatchLocationCode) {

    /** A carton whose dispatch area is not asked for. */
    public ShippedCarton(String lpn, String sku, String lotNumber, int quantity) {
        this(lpn, sku, lotNumber, quantity, null);
    }
}
