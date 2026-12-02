package com.stockflow.order.internal.service;

import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.order.api.ProductionProgressCards;
import com.stockflow.order.internal.domain.CancellationRequestRepository;
import com.stockflow.order.internal.domain.CancellationRequestStatus;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.domain.ReturnRequestRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * {@link AfterSalesCards} and {@link ProductionProgressCards} over the order module's own repositories (CHAT-HOP-DONG
 * D11): plain reads, never a lock - the chat's card listeners lock only their conversation, and an order row is never
 * locked by the chat (lock order, {@code chat/package-info.java}).
 */
@Component
@Transactional(readOnly = true)
class AfterSalesCardsAdapter implements AfterSalesCards, ProductionProgressCards {

    private static final String VND = "VND";

    private final CancellationRequestRepository cancellations;
    private final ReturnRequestRepository returns;
    private final DeliveryFailureCases failures;
    private final ProductionOrderRepository productionOrders;
    private final OrderRepository orders;
    private final DeliveryBatchService batches;

    AfterSalesCardsAdapter(CancellationRequestRepository cancellations, ReturnRequestRepository returns,
                           DeliveryFailureCases failures, ProductionOrderRepository productionOrders,
                           OrderRepository orders, DeliveryBatchService batches) {
        this.cancellations = cancellations;
        this.returns = returns;
        this.failures = failures;
        this.productionOrders = productionOrders;
        this.orders = orders;
        this.batches = batches;
    }

    @Override
    public Optional<CancellationCard> cancellation(UUID requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return cancellations.findById(requestId).flatMap(request -> order(request.orderId()).map(order -> {
            BigDecimal retained = request.status() == CancellationRequestStatus.APPROVED
                    ? order.cancellationRetainedAmount() : null;
            return new CancellationCard(request.id(), order.id().value(), order.orderNumber().value(),
                    order.customerId(), request.status().name(), String.valueOf(request.reasonCode()),
                    request.requestedAt(), request.decidedAt(), request.decisionNote(),
                    retained != null && retained.signum() > 0 ? retained : null, VND);
        }));
    }

    @Override
    public Optional<ReturnCard> returnRequest(UUID returnRequestId) {
        if (returnRequestId == null) {
            return Optional.empty();
        }
        return returns.findById(returnRequestId).map(r -> new ReturnCard(r.id(), r.rmaNumber(), r.orderId(),
                r.orderNumber(), r.customerId(), r.status().name(), r.returnDeadline(),
                r.lines().stream().map(line -> new ReturnLine(line.sku(), line.requestedQuantity(),
                        line.approvedQuantity())).toList(),
                r.settledAt() == null ? null : r.settlementAmount(), r.currency() == null ? VND : r.currency(),
                latest(r.closedAt(), r.settledAt(), r.receivedAt(), r.decidedAt(), r.requestedAt())));
    }

    @Override
    public Optional<DeliveryFailureCard> deliveryFailure(UUID caseId) {
        if (caseId == null) {
            return Optional.empty();
        }
        return failures.find(caseId).flatMap(failure -> order(failure.orderId()).map(order -> {
            DeliveryFailureCase.Redelivery redelivery = failure.redelivery();
            Integer rides = redelivery == null || redelivery.travelsWithBatchId() == null ? null
                    : batches.batch(order, redelivery.travelsWithBatchId()).map(DeliveryBatch::seq).orElse(null);
            return new DeliveryFailureCard(failure.id(), order.id().value(), order.orderNumber().value(),
                    order.customerId(), failure.shipmentId(), failure.status().name(),
                    failure.failureReason() == null ? null : failure.failureReason().name(),
                    redelivery == null ? null : redelivery.mode() == RedeliveryMode.OWN_TRIP ? "ALONE" : "WITH_BATCH",
                    rides, redelivery == null ? null : redelivery.feeGross(), VND, failure.redeliveryShipmentId(),
                    latest(failure.closedAt(), failure.redeliveredAt(), failure.decidedAt(), failure.goodsBackAt(),
                            failure.openedAt()));
        }));
    }

    @Override
    public Optional<ProductionProgressCards.Card> card(UUID productionOrderId) {
        if (productionOrderId == null) {
            return Optional.empty();
        }
        return productionOrders.findById(productionOrderId).filter(p -> p.sentAt() != null)
                .flatMap(production -> order(production.salesOrderId()).map(order -> {
                    int ordered = production.lines().stream().mapToInt(ProductionOrder.Line::cartons).sum();
                    int received = production.lines().stream().mapToInt(ProductionOrder.Line::receivedCartons).sum();
                    Integer seq = production.deliveryBatchId() == null ? null
                            : batches.batch(order, production.deliveryBatchId()).map(DeliveryBatch::seq).orElse(null);
                    return new ProductionProgressCards.Card(production.id(), production.code(), order.id().value(),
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
