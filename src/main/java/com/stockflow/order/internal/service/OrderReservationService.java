package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.HoldView;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.api.OrderReservations;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ShortfallCards;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@link OrderReservations} on the order's row lock. */
@Service
@Transactional
class OrderReservationService implements OrderReservations {

    private static final Logger log = LoggerFactory.getLogger(OrderReservationService.class);

    private final OrderRepository orders;
    private final com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords;

    OrderReservationService(OrderRepository orders,
                            com.stockflow.order.internal.domain.DeliveryBatchRecords batchRecords) {
        this.orders = orders;
        this.batchRecords = batchRecords;
    }

    @Override
    public void replaceHold(UUID orderId, UUID reservationId, Collection<UUID> replacements) {
        Order order = orders.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        if (order.replaceReservation(reservationId, List.copyOf(replacements))) {
            orders.save(order);
            // 4B-8: a reallocated hold still stands for its delivery batch.
            batchRecords.carry(reservationId, replacements);
            if (shortfallCards != null) {
                // P7c: and for its make-up delivery, or the failed delivery it delivers again.
                shortfallCards.carry(reservationId, replacements);
                deliveryFailures.carry(reservationId, replacements);
            }
            log.info("Order {}: hold {} reallocated to {} hold(s)", order.orderNumber(), reservationId,
                    replacements.size());
        }
    }

    private com.stockflow.order.internal.domain.ShortfallCards shortfallCards;
    private com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures;
    private InventoryService inventory;

    /** Injected by setter: the constructor is the one the module's tests build (P7c). */
    @org.springframework.beans.factory.annotation.Autowired
    void redeliveries(com.stockflow.order.internal.domain.ShortfallCards shortfallCards,
                      com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures,
                      InventoryService inventory) {
        this.shortfallCards = shortfallCards;
        this.deliveryFailures = deliveryFailures;
        this.inventory = inventory;
    }

    @Override
    public void cartonRemoved(UUID orderId, UUID reservationId) {
        // No order lock: the row is the batch's record of the hold, and the batch was released already - nothing that
        // holds or releases for a batch (both under the order's lock) reads a released batch's rows to change them. A
        // make-up's is read after its release too, to hold or print the carton again: a reader that comes first finds
        // the carton still there and asks for nothing, and the next one finds it gone.
        boolean madeUp = shortfallCards != null && shortfallCards.cartonRemoved(reservationId);
        if (batchRecords.forget(orderId, reservationId) || madeUp) {
            log.info("Order {}: hold {} no longer stands for its delivery - its carton was removed",
                    orderId, reservationId);
        }
    }

    @Override
    public void holdReplacement(UUID orderId, UUID orderLineId, UUID deliveryBatchId, UUID redeliveryKey,
                                Collection<UUID> reservationIds) {
        if (reservationIds == null || reservationIds.isEmpty()) {
            return;
        }
        Order order = orders.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        order.holdMore(orderLineId, List.copyOf(reservationIds));
        orders.save(order);
        if (redeliveryKey != null) {
            // The task picks what is held for its redelivery or make-up, not for the old batch it belongs to.
            if (shortfallCards.find(redeliveryKey).isPresent()) {
                shortfallCards.recordHolds(redeliveryKey, orderLineId, reservationIds);
            } else {
                deliveryFailures.recordHolds(redeliveryKey, orderLineId, reservationIds);
            }
        } else if (deliveryBatchId != null) {
            batchRecords.recordHolds(orderId, deliveryBatchId, orderLineId, reservationIds);
        }
        log.info("Order {}: line {} holds {} replacement hold(s) for a carton removed at the check station",
                order.orderNumber(), orderLineId, reservationIds.size());
    }

    @Override
    public void giveBackReserve(UUID orderId, UUID redeliveryKey, UUID orderLineId, int units) {
        if (redeliveryKey == null || shortfallCards.find(redeliveryKey).isEmpty()) {
            return;
        }
        Order order = orders.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        List<UUID> held = shortfallCards.holdsOf(redeliveryKey).stream()
                .filter(hold -> hold.orderLineId().equals(orderLineId)).map(ShortfallCards.Hold::reservationId).toList();
        int left = units;
        for (HoldView reserve : inventory.holds(held)) {
            // By SKU, on no carton: an allocation is a pick line's.
            if (left <= 0 || reserve.status() != HoldView.Status.HELD || reserve.locationCode() != null) {
                continue;
            }
            int given = Math.min(left, reserve.quantity());
            Optional<UUID> kept = inventory.shrinkHold(reserve.reservationId(), reserve.quantity() - given);
            if (kept.isPresent()) {
                order.holdMore(orderLineId, List.of(kept.get()));
                orders.save(order);
                shortfallCards.carry(reserve.reservationId(), List.of(kept.get()));
            }
            left -= given;
        }
    }
}
