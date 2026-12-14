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

    private com.stockflow.order.internal.domain.ShortfallCards shortfallCards;

    /** P8: the cards whose make-up shipments a batch's first delivery leaves out ({@link #batchReceipts}). */
    @org.springframework.beans.factory.annotation.Autowired
    void shortfallCards(com.stockflow.order.internal.domain.ShortfallCards shortfallCards) {
        this.shortfallCards = shortfallCards;
    }

    /**
     * P8 (15 §4.1 step 2a, BR-38): per batch of the signed schedule, its first delivery once it is over - the shipments
     * that carried the batch's goods (not a make-up shipment, which settles the shortfall; not one whose units left it -
     * carried again by a redelivery, or closed) all DELIVERED or DELIVERED_WITH_EXCEPTIONS, one of them with
     * exceptions - what they carried and what the customer received, at each order line's unit price with VAT per
     * carton (the reduction's price, {@link ShortfallCardService#grossPerCarton}). A batch still waiting for one of its
     * shipments, or one with a failed shipment not delivered again, is not here yet.
     */
    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, BatchReceipt> batchReceipts(UUID orderId) {
        Order order = orders.findById(new OrderId(orderId)).orElse(null);
        if (order == null || order.shipments().isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Set<UUID> makeUps = shortfallCards == null ? java.util.Set.of() : shortfallCards.ofOrder(orderId)
                .stream().map(com.stockflow.order.internal.domain.ShortfallCard::makeUpShipmentId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        java.util.Map<UUID, com.stockflow.order.internal.domain.OrderLine> lines = new java.util.HashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        java.util.Map<UUID, java.util.List<OrderShipment>> byBatch = new java.util.LinkedHashMap<>();
        for (OrderShipment shipment : order.shipments()) {
            if (shipment.deliveryBatchId() == null || makeUps.contains(shipment.id())
                    || shipment.redeliveredAt() != null || !shipment.holdsUnits() && !shipment.awaitsDecision()
                    && shipment.status() != com.stockflow.order.api.OrderShipmentStatus.DELIVERED
                    && shipment.status() != com.stockflow.order.api.OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
                continue;
            }
            byBatch.computeIfAbsent(shipment.deliveryBatchId(), batch -> new java.util.ArrayList<>()).add(shipment);
        }
        java.util.Map<UUID, BatchReceipt> receipts = new java.util.HashMap<>();
        byBatch.forEach((batchId, shipments) -> {
            boolean over = shipments.stream().allMatch(s -> s.outcomeAt() != null
                    && (s.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED
                    || s.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS));
            boolean exceptions = shipments.stream()
                    .anyMatch(s -> s.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
            if (!over || !exceptions) {
                return;
            }
            java.math.BigDecimal carried = java.math.BigDecimal.ZERO;
            java.math.BigDecimal received = java.math.BigDecimal.ZERO;
            for (OrderShipment shipment : shipments) {
                for (var entry : shipment.quantities().entrySet()) {
                    var line = lines.get(entry.getKey());
                    if (line == null) {
                        continue;
                    }
                    int perCarton = line.unitsPerCarton() == null || line.unitsPerCarton() <= 0 ? 1
                            : line.unitsPerCarton();
                    int cartons = entry.getValue() / perCarton;
                    int got = shipment.status() == com.stockflow.order.api.OrderShipmentStatus.DELIVERED ? cartons
                            : Math.min(cartons, shipment.receivedCartons().getOrDefault(entry.getKey(), 0));
                    java.math.BigDecimal gross = ShortfallCardService.grossPerCarton(line);
                    carried = carried.add(gross.multiply(java.math.BigDecimal.valueOf(cartons)));
                    received = received.add(gross.multiply(java.math.BigDecimal.valueOf(got)));
                }
            }
            java.time.Instant at = shipments.stream().map(OrderShipment::outcomeAt).max(java.time.Instant::compareTo)
                    .orElseThrow();
            if (carried.signum() > 0) {
                receipts.put(batchId, new BatchReceipt(batchId, carried, received, at));
            }
        });
        return receipts;
    }

    private static InstallmentOrder toInstallmentOrder(Order order) {
        return new InstallmentOrder(order.id().value(), order.orderNumber().value(), order.customerId(),
                order.status().name(), order.total().currency().getCurrencyCode(), order.status().mayBePutOnHold(),
                order.status() == OrderStatus.ON_HOLD
                        && order.holdReason() == HoldReason.CREDIT);
    }
}
