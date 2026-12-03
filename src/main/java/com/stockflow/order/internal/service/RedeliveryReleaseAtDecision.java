package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.contracts.DeliveryFailureCaseChanged;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * WF-05 redelivery (team decision 2026-12-03): goods Sales decided to deliver again on a trip of their own, whose
 * cartons all still wait in the dispatch area they came back to, are released at that decision - no warehouse manager
 * step, no picking: the release opens their task with every carton taken where it waits
 * ({@link OrderReleaseService#releasableAtDecision}, {@code RedeliveryReadyForCheck}), so the order is straight at the
 * carton check. Anything else - a batch on its way out, a carton put away, the next batch to ride with - is released by
 * the warehouse manager as before.
 *
 * <p>After the decision's commit, in the release's own transaction: a release refused now ({@link BusinessException})
 * rolls back alone and leaves the decision standing for the warehouse manager. {@code @Async @TransactionalEventListener}
 * rather than {@code @ApplicationModuleListener}, whose outer transaction a refused release would mark for rollback.
 * The release itself is idempotent on the case: a case released already is not released again.</p>
 */
@Component
class RedeliveryReleaseAtDecision {

    private static final Logger log = LoggerFactory.getLogger(RedeliveryReleaseAtDecision.class);

    private final OrderReleaseService releases;

    RedeliveryReleaseAtDecision(OrderReleaseService releases) {
        this.releases = releases;
    }

    @Async
    @TransactionalEventListener
    public void on(DeliveryFailureCaseChanged event) {
        if (!"REDELIVERY".equals(event.status())) {
            return;
        }
        releases.releasableAtDecision(event.orderId(), event.caseId()).ifPresent(at -> {
            try {
                releases.release(event.orderId(), at.warehouseId(), at.decidedBy());
                log.info("Order {}: the goods of case {} released at Sales' decision, straight to the carton check",
                        event.orderNumber(), event.caseId());
            } catch (BusinessException refused) {
                log.info("Order {}: case {} not released at Sales' decision ({}); the warehouse manager releases it",
                        event.orderNumber(), event.caseId(), refused.errorCode());
            }
        });
    }
}
