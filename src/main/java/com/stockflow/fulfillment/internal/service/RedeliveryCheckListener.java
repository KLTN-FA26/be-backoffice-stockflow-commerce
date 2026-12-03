package com.stockflow.fulfillment.internal.service;

import com.stockflow.contracts.RedeliveryReadyForCheck;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * WF-05 redelivery (team decision 2026-12-03): goods released to be delivered again on a trip of their own, every
 * carton still in the dispatch area, skip picking - their task is opened with each carton taken where it waits, and the
 * order is at the carton check ({@link FulfillmentServiceImpl#openRedeliveryAtCheck}). After the release's commit;
 * delivered again after a failure, it opens nothing twice (the case's task found under the order's lock).
 */
@Component
class RedeliveryCheckListener {

    private final FulfillmentServiceImpl fulfillment;

    RedeliveryCheckListener(FulfillmentServiceImpl fulfillment) {
        this.fulfillment = fulfillment;
    }

    @ApplicationModuleListener
    public void on(RedeliveryReadyForCheck event) {
        fulfillment.openRedeliveryAtCheck(event.orderId(), event.caseId(), event.releasedBy());
    }
}
