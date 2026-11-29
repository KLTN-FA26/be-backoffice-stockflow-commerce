package com.stockflow.fulfillment.internal.service;

import com.stockflow.contracts.OrderShippingWarehouseChanged;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Sales changed an order's shipping warehouse (kltn-docs 17 §4.2 step 2): the load estimate of the old warehouse no
 * longer answers for the order - other trucks, other stock - so it is superseded (role screens W-3, decision B1: the
 * existing SUPERSEDED status, nothing new). The order page then names it as stale and asks for a new estimate.
 *
 * <p>After the commit, in a transaction of its own: the change holds the order's row lock and the SKU locks of its
 * stock; superseding takes only the source's advisory lock ({@link LoadEstimates#supersedeAwayFrom}), the one storing an
 * estimate takes after the order's row lock, so the two never wait on each other in opposite orders. An estimate made
 * at the new warehouse in the meantime is left current. Idempotent: a redelivered event finds nothing left to
 * supersede.</p>
 */
@Component("fulfillmentShippingWarehouseChangedListener")
class ShippingWarehouseChangedListener {

    private final LoadEstimates estimates;

    ShippingWarehouseChangedListener(LoadEstimates estimates) {
        this.estimates = estimates;
    }

    @ApplicationModuleListener
    public void on(OrderShippingWarehouseChanged event) {
        estimates.supersedeAwayFrom(event.orderId(), event.warehouseId());
    }
}
