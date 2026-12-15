package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ProductionOrderStatusChanged;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Makes a production order's plate sets when it goes into production (THIET-KE c.12; SOAT-THIET-KE): every path there
 * - the start of mass printing ({@code ProductionOrderService.startProduction}), the customer approving the print
 * sample ({@code ProductionSampleService}), goods received before either ({@code ProductionOrderReceivingService}) -
 * saves the production order, whose repository publishes a change to {@code IN_PRODUCTION}; this calls
 * {@link PlateSetService#markMade} for it, in the same transaction.
 *
 * <p>Synchronous, like {@link ProductionOrderProgressListener}: the deferred {@code tg_production_order_plates_made}
 * refuses at commit a production order in production with a set not made, so the sets move with it or the whole
 * transaction rolls back. Lock order: the caller holds the sales order and the production order; the plate sets come
 * after them ({@code plate-set:<sku>}, then the sets' rows), and nothing is locked after.</p>
 */
@Component
class PlateSetProductionListener {

    private final ProductionOrderRepository productionOrders;
    private final PlateSetService plateSets;

    PlateSetProductionListener(ProductionOrderRepository productionOrders, PlateSetService plateSets) {
        this.productionOrders = productionOrders;
        this.plateSets = plateSets;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(ProductionOrderStatusChanged change) {
        if (change.to() != ProductionOrderStatus.IN_PRODUCTION) {
            return;
        }
        ProductionOrder production = productionOrders.findById(change.productionOrderId()).orElseThrow();
        if (production.productionStartedAt() == null) {
            return;
        }
        plateSets.markMade(production.id(), production.producerId(), production.productionStartedAt(),
                production.lines().stream().map(ProductionOrder.Line::plateSetId).distinct().toList(), change.by());
    }
}
