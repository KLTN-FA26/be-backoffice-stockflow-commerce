package com.stockflow.order.internal.service;

import com.stockflow.order.api.ProductionProgressCards;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * {@link ProductionProgressCards} over the order module's own repositories (CHAT-HOP-DONG D11.4): plain reads, never
 * a lock - the chat's card listeners lock only their conversation. Customer-safe milestones only: no producer, no cost.
 */
@Component
@Transactional(readOnly = true)
class ProductionProgressCardsAdapter implements ProductionProgressCards {

    private final ProductionOrderRepository productionOrders;
    private final OrderRepository orders;
    private final DeliveryBatchService batches;

    ProductionProgressCardsAdapter(ProductionOrderRepository productionOrders, OrderRepository orders,
                                   DeliveryBatchService batches) {
        this.productionOrders = productionOrders;
        this.orders = orders;
        this.batches = batches;
    }

    @Override
    public Optional<Card> card(UUID productionOrderId) {
        if (productionOrderId == null) {
            return Optional.empty();
        }
        return productionOrders.findById(productionOrderId).filter(p -> p.sentAt() != null)
                .flatMap(production -> order(production.salesOrderId()).map(order -> {
                    int ordered = production.lines().stream().mapToInt(ProductionOrder.Line::cartons).sum();
                    int received = production.lines().stream().mapToInt(ProductionOrder.Line::receivedCartons).sum();
                    Integer seq = production.deliveryBatchId() == null ? null
                            : batches.batch(order, production.deliveryBatchId()).map(DeliveryBatch::seq).orElse(null);
                    return new Card(production.id(), production.code(), order.id().value(),
                            order.orderNumber().value(), order.customerId(), seq, stage(production, ordered, received),
                            production.expectedCompletionDate(), ordered, received,
                            latest(production.closedAt(), production.cancelledAt(), production.productionStartedAt(),
                                    production.sentAt()));
                }));
    }

    /** The customer's milestones (D11.4), from the production order's status and what arrived. */
    static String stage(ProductionOrder production, int ordered, int received) {
        return switch (production.status()) {
            case DRAFT, PENDING_APPROVAL, SENT, ACCEPTED -> "ORDERED";
            case SAMPLE_PENDING -> "SAMPLE_PENDING";
            case IN_PRODUCTION -> received > 0 ? "PARTLY_ARRIVED" : "PRINTING";
            case PARTIALLY_RECEIVED -> "PARTLY_ARRIVED";
            case RECEIVED -> "ARRIVED";
            case CLOSED -> received >= ordered ? "ARRIVED" : "STOPPED";
            case CANCELLED -> "STOPPED";
        };
    }

    private Optional<Order> order(UUID orderId) {
        return orderId == null ? Optional.empty() : orders.findById(new OrderId(orderId));
    }

    private static Instant latest(Instant... moments) {
        return Stream.of(moments).filter(Objects::nonNull).max(Instant::compareTo).orElse(null);
    }
}
