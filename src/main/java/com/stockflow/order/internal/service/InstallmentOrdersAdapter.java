package com.stockflow.order.internal.service;

import com.stockflow.order.api.HoldReason;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.repository.OrderHistoryNotes;
import com.stockflow.payment.api.HandedOverGoods;
import com.stockflow.payment.api.InstallmentOrder;
import com.stockflow.payment.api.InstallmentOrders;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The order module's answer to payment about the order of an installment (4B-10): whose it is, where it stands, when it
 * was delivered in full. Handed to payment by Spring; see {@link InstallmentOrders} for why payment does not call the
 * order module itself.
 *
 * <p>{@link #lockForPayment} joins payment's transaction and takes the order's row lock there, so a receipt, a void, a
 * refund record, a cancellation and a handover of one order never interleave: each sees the others' result.</p>
 */
@Component
class InstallmentOrdersAdapter implements InstallmentOrders {


    private final OrderRepository orders;
    private final DeliveryBatchService batches;
    private final OrderHistoryNotes notes;
    private final com.stockflow.order.internal.domain.SalesContractRepository contracts;
    private final com.stockflow.order.internal.repository.DeliveryBatchLabelsQuery batchLabels;

    InstallmentOrdersAdapter(OrderRepository orders, DeliveryBatchService batches,
                             OrderHistoryNotes notes, com.stockflow.order.internal.domain.SalesContractRepository contracts,
                             com.stockflow.order.internal.repository.DeliveryBatchLabelsQuery batchLabels) {
        this.contracts = contracts;
        this.batchLabels = batchLabels;
        this.orders = orders;
        this.batches = batches;
        this.notes = notes;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasPaymentBatch(UUID orderId, UUID batchId) {
        return contracts.findLiveByOrderId(orderId)
                .filter(c -> c.status() == com.stockflow.order.internal.domain.SalesContractStatus.SIGNED)
                .map(c -> c.schedule().stream().anyMatch(b -> b.id().equals(batchId))).orElse(false);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, DeliveryBatchLabel> deliveryBatchLabels(java.util.Collection<UUID> deliveryBatchIds) {
        return batchLabels.of(deliveryBatchIds);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, java.time.Instant> batchesDeliveredAt(UUID orderId) {
        return orders.findById(new OrderId(orderId)).map(batches::deliveredBatches).orElse(java.util.Map.of());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<InstallmentOrder> lockForPayment(UUID orderId) {
        return orders.findByIdForUpdate(new OrderId(orderId)).map(InstallmentOrdersAdapter::toInstallmentOrder);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<InstallmentOrder> find(UUID orderId) {
        return orders.findById(new OrderId(orderId)).map(InstallmentOrdersAdapter::toInstallmentOrder);
    }

    /**
     * WF-05 X-3 (BE-02, BE-04; Q-3): from the order's facts, whatever its status ({@code Order.deliveredInFullAt}) -
     * present once nothing of it is still coming (every unit delivered, or closed: the rest, a carrier's return at its
     * receipt, a lost shipment) and something was delivered; the latest of the last delivery and those closures. A
     * status set kept here before missed PARTIALLY_FULFILLED orders whose rest came back, whose installment after
     * delivery then never fell due, and took the date of whichever delivery was recorded last.
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<java.time.Instant> deliveredInFullAt(UUID orderId) {
        return orders.findById(new OrderId(orderId)).flatMap(Order::deliveredInFullAt);
    }

    /** WF-05 Q-3, Q-19 (audit r2 money M-1): {@code Order.endedWithNothingDeliveredAt}, from the order's facts. */
    @Override
    @Transactional(readOnly = true)
    public Optional<java.time.Instant> endedWithNothingDeliveredAt(UUID orderId) {
        return orders.findById(new OrderId(orderId)).flatMap(Order::endedWithNothingDeliveredAt);
    }

    /** WF-05 Q-12 (audit r2 contract M-1): the shipments Sales closed as lost, from their closures on record. */
    @Override
    @Transactional(readOnly = true)
    public java.util.Set<UUID> lostShipments(java.util.Collection<UUID> shipmentIds) {
        return notes.lostShipments(shipmentIds);
    }

    /**
     * Every shipment the order knows of left with a carrier - the order hears of one only at its handover - so all of
     * them count, delivered, failed, brought back or lost alike: unlike {@link HandedOverBatches}, which leaves out what
     * a closure may still close, this is what a receipt paid before handover let go (WF-05 Q-20).
     */
    @Override
    @Transactional(readOnly = true)
    public HandedOverGoods handedOverGoods(UUID orderId) {
        return orders.findById(new OrderId(orderId))
                .filter(order -> !order.shipments().isEmpty())
                .map(order -> new HandedOverGoods(true, order.shipments().stream()
                        .map(OrderShipment::deliveryBatchId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toUnmodifiableSet())))
                .orElse(HandedOverGoods.NONE);
    }

    private static InstallmentOrder toInstallmentOrder(Order order) {
        return new InstallmentOrder(order.id().value(), order.orderNumber().value(), order.customerId(),
                order.status().name(), order.total().currency().getCurrencyCode(), order.status().mayBePutOnHold(),
                order.status() == OrderStatus.ON_HOLD
                        && order.holdReason() == HoldReason.CREDIT);
    }
}
