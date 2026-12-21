package com.stockflow.order.internal.service;

import com.stockflow.contracts.CustomerSkuStatusChanged;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A customer SKU made OBSOLETE retires the plate sets no SKU still sold prints with (KE-HOACH 3.11.6:
 * {@code RETIRED(SKU_RETIRED)}); a BLOCKED SKU may be sold again, so its sets stay. After the SKU's commit, in a
 * transaction of its own, retried by the event publication registry; idempotent.
 */
@Component
class PlateSetSkuListener {

    private final PlateSetService plateSets;

    PlateSetSkuListener(PlateSetService plateSets) {
        this.plateSets = plateSets;
    }

    @ApplicationModuleListener
    public void on(CustomerSkuStatusChanged changed) {
        if ("OBSOLETE".equals(changed.status())) {
            plateSets.skuRetired(changed.sku());
        }
    }
}
