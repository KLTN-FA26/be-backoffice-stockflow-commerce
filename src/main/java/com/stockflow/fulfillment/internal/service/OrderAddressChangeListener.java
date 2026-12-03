package com.stockflow.fulfillment.internal.service;

import com.stockflow.contracts.OrderShippingAddressChanged;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * LC-DOIDC (owner decision, 2026-12-02): an order's delivery address changed - the labels of its cartons print it, so
 * each carton that has a label gets the next version (reason {@code SPEC_CHANGED}, the old version is void) and shows
 * "needs reprint" until the new label is printed (decision 04/12/2026: nothing is scanned - a vehicle's document pack and
 * its handover are refused while a carton waits for its label, and the pack is outdated anyway: it prints the address).
 * The pick is locked first, as every writer of a check session does.
 * An order whose cartons have no label yet has nothing here.
 */
@Component("fulfillmentOrderAddressChangeListener")
class OrderAddressChangeListener {

    private final PickJpaRepository picks;
    private final PackJpaRepository packs;
    private final CartonCheckService cartonChecks;

    OrderAddressChangeListener(PickJpaRepository picks, PackJpaRepository packs, CartonCheckService cartonChecks) {
        this.picks = picks;
        this.packs = packs;
        this.cartonChecks = cartonChecks;
    }

    @ApplicationModuleListener
    public void on(OrderShippingAddressChanged event) {
        picks.lockAllByOrderId(event.orderId()).forEach(pick -> packs.findByPickId(pick.getId())
                .ifPresent(pack -> cartonChecks.reissueLabelsForAddressChange(pick, pack)));
    }
}
