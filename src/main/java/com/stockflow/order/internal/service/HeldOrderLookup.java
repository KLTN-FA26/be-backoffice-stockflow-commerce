package com.stockflow.order.internal.service;

import com.stockflow.inventory.api.HeldOrders;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Answers inventory's {@link HeldOrders} (WF-05 redelivery, team decision 2026-12-02): the status of each order whose
 * returned cartons wait in a dispatch area, for the warehouse manager planning a putaway trip. No data scope of its own
 * - the warehouse reading its own cartons reads only the orders they name, as {@link ReturnedShipmentCaseLookup}.
 */
@Service
@Transactional(readOnly = true)
class HeldOrderLookup implements HeldOrders {

    private final OrderRepository orders;

    HeldOrderLookup(OrderRepository orders) {
        this.orders = orders;
    }

    @Override
    public Map<UUID, HeldOrder> ordersOf(Collection<UUID> orderIds) {
        List<UUID> ids = orderIds == null ? List.of()
                : orderIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return orders.findAllForReading(ids).stream().collect(Collectors.toMap(order -> order.id().value(),
                HeldOrderLookup::held, (a, b) -> a));
    }

    private static HeldOrder held(Order order) {
        return new HeldOrder(order.id().value(), order.orderNumber().value(), order.status().name(),
                order.holdReason() == null ? null : order.holdReason().name());
    }
}
