package com.stockflow.order.internal.service;

import com.stockflow.notification.api.ProductionOrderDirectory;
import com.stockflow.notification.api.ShortSalesOrder;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.ShortfallCards;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;

/** The order module's side of {@link ProductionOrderDirectory}, whose javadoc says why the dependency runs this way. */
@Component
class ProductionOrderShortageDirectory implements ProductionOrderDirectory {

    private final ProductionOrderRepository productionOrders;
    private final OrderRepository orders;
    private final ShippingWarehouseService shippingWarehouses;
    private final ShortfallCards shortfallCards;

    ProductionOrderShortageDirectory(ProductionOrderRepository productionOrders, OrderRepository orders,
                                     ShippingWarehouseService shippingWarehouses, ShortfallCards shortfallCards) {
        this.shortfallCards = shortfallCards;
        this.productionOrders = productionOrders;
        this.orders = orders;
        this.shippingWarehouses = shippingWarehouses;
    }

    /**
     * Read without locks, for a message: the sales order's stock coverage at its shipping warehouse as the order's
     * own screens show it, narrowed to the SKUs of the production order, with what its make-up deliveries not released
     * yet still lack of them (no batch of the coverage is short of those). An order with no signed contract has no
     * coverage to be short of.
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<ShortSalesOrder> shortSalesOrder(UUID productionOrderId) {
        return productionOrders.findById(productionOrderId).flatMap(production -> orders
                .findById(new OrderId(production.salesOrderId())).filter(order -> !order.status().isTerminal())
                .filter(com.stockflow.order.internal.domain.Order::paidByContract).flatMap(order -> {
                    Set<String> skus = production.lines().stream()
                            .map(com.stockflow.order.internal.domain.ProductionOrder.Line::sku)
                            .collect(Collectors.toSet());
                    int missing = shippingWarehouses.coverage(order.id().value()).lines().stream()
                            .filter(line -> skus.contains(line.sku()))
                            .mapToInt(ShippingWarehouseService.LineCoverage::shortCartons).sum()
                            + shortfallCards.makeUpsOf(order.id().value()).stream()
                            .filter(ShortfallCard::makeUpAwaitingRelease).mapToInt(card -> {
                                var lacking = shippingWarehouses.makeUpShortCartons(order, card);
                                return card.lines().stream().filter(line -> skus.contains(line.sku()))
                                        .mapToInt(line -> lacking.getOrDefault(line.orderLineId(), 0)).sum();
                            }).sum();
                    return missing > 0 ? Optional.of(new ShortSalesOrder(order.orderNumber().value(), missing))
                            : Optional.empty();
                }));
    }
}
