package com.stockflow.order.internal.service;

import com.stockflow.contracts.PlatePriceSaved;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Prices the plate sets a saved price concerns, after that save committed and in a transaction of its own
 * ({@link PlateSetService#takePrice}, idempotent, so a publication retried changes nothing twice). Not in the save: it
 * holds the price's lock, and a set being born asks for that lock while it holds its SKUs' locks.
 */
@Component
class PlatePriceSavedListener {

    private static final Logger log = LoggerFactory.getLogger(PlatePriceSavedListener.class);

    private final PlateSetService plateSets;

    PlatePriceSavedListener(PlateSetService plateSets) {
        this.plateSets = plateSets;
    }

    @ApplicationModuleListener
    public void on(PlatePriceSaved saved) {
        int priced = plateSets.takePrice(saved.methodCode(), saved.printProductTypeId(), saved.savedBy());
        if (priced > 0) {
            log.info("Plate price of {} saved: {} plate set(s) take it", saved.methodCode(), priced);
        }
    }
}
