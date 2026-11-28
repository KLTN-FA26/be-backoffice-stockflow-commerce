package com.stockflow.order.internal.service;

import com.stockflow.contracts.ShortageProductionOrdersAffected;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderKind;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ShortageCard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What "Giảm số thùng" does to the open production orders that were making the cartons it dropped (kltn-docs 17 §4.14
 * step 58; owner decision UNH-R2-1129, 29/11), when the batch still has cartons (a batch emptied has its production orders
 * stopped by the closure's rule, D52, {@link SalesOrderCancellationListener}):
 *
 * <ul>
 *   <li>before mass printing (draft, sent, accepted, sample pending): the production order makes exactly the dropped
 *       cartons less - {@link ProductionOrderService#reduceCartons}; one left with nothing is cancelled as a cancellation
 *       stops it;</li>
 *   <li>from {@code IN_PRODUCTION} on: nothing is changed - the coordinator is told and decides.</li>
 * </ul>
 *
 * <p>Per order line of the card: when any production order already in production covers it, the line is left to the
 * coordinator whole (no partial guess about which order's cartons are the dropped ones); otherwise the dropped cartons come
 * off the production orders before mass printing that make it, in the order they were drawn up, each by at most what it still
 * has to make. A replacement production order (17 §4.13) makes up damaged cartons, not missing ones: never touched. Runs
 * in the card's transaction, under the sales order's lock; the coordinators are told after the commit
 * ({@link ShortageProductionOrdersAffected}).</p>
 */
@Service
@Transactional
class ShortageProductionOrders {

    private static final Logger log = LoggerFactory.getLogger(ShortageProductionOrders.class);

    private static final java.util.Set<ProductionOrderStatus> IN_PRODUCTION = java.util.EnumSet.of(
            ProductionOrderStatus.IN_PRODUCTION, ProductionOrderStatus.PARTIALLY_RECEIVED);

    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderService service;
    private final OrderEventPublisher events;
    private final Clock clock;

    ShortageProductionOrders(ProductionOrderRepository productionOrders, ProductionOrderService service,
                             OrderEventPublisher events, Clock clock) {
        this.productionOrders = productionOrders;
        this.service = service;
        this.events = events;
        this.clock = clock;
    }

    /**
     * @param card              the card carried out, whose lines are the cartons dropped
     * @param shippingWarehouse the order's shipping warehouse, whose coordinators are told; may be null
     */
    void follow(ShortageCard card, String orderNumber, UUID shippingWarehouse, UUID by) {
        List<ProductionOrder> open = productionOrders.ofSalesOrder(card.orderId()).stream()
                .filter(p -> p.status().open() && card.deliveryBatchId().equals(p.deliveryBatchId())
                        && p.kind() == ProductionOrderKind.STANDARD)
                .toList();
        if (open.isEmpty()) {
            return;
        }
        Map<UUID, Map<UUID, Integer>> lowered = new HashMap<>();
        List<ProductionOrder> decide = new ArrayList<>();
        for (ShortageCard.Line line : card.lines()) {
            List<ProductionOrder> covering = open.stream().filter(p -> p.outstandingCartons(line.orderLineId()) > 0)
                    .toList();
            if (covering.isEmpty()) {
                continue;
            }
            List<ProductionOrder> started = covering.stream().filter(p -> IN_PRODUCTION.contains(p.status())).toList();
            if (!started.isEmpty()) {
                started.stream().filter(p -> !decide.contains(p)).forEach(decide::add);
                continue;
            }
            int remaining = line.missingCartons();
            for (ProductionOrder production : covering) {
                int takes = Math.min(remaining, production.outstandingCartons(line.orderLineId()));
                if (takes > 0) {
                    lowered.computeIfAbsent(production.id(), k -> new HashMap<>()).merge(line.orderLineId(), takes,
                            Integer::sum);
                    remaining -= takes;
                }
            }
        }
        List<String> loweredCodes = new ArrayList<>();
        for (ProductionOrder production : open) {
            Map<UUID, Integer> drops = lowered.get(production.id());
            if (drops == null) {
                continue;
            }
            boolean nothingLeft = production.lines().stream()
                    .allMatch(l -> drops.getOrDefault(l.orderLineId(), 0) >= l.cartons());
            if (nothingLeft) {
                service.cancel(production.id(), production.version(), fitted(("Sales order %s: shortage card %s dropped "
                        + "every carton this production order was making (Giảm số thùng)").formatted(orderNumber,
                        card.code())), by);
            } else {
                service.reduceCartons(production.id(), drops);
            }
            loweredCodes.add(production.code());
        }
        if (loweredCodes.isEmpty() && decide.isEmpty()) {
            return;
        }
        log.info("Order {}: shortage card {} dropped cartons - {} production order(s) lowered, {} left to the coordinator",
                orderNumber, card.code(), loweredCodes.size(), decide.size());
        events.publish(new ShortageProductionOrdersAffected(card.id(), card.code(), card.orderId(), orderNumber,
                card.missingCartons(), loweredCodes, decide.stream().map(ProductionOrder::code).toList(),
                shippingWarehouse, clock.instant()));
    }

    private static String fitted(String reason) {
        return reason.length() <= ProductionOrder.TEXT_MAX ? reason : reason.substring(0, ProductionOrder.TEXT_MAX);
    }
}
