package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.DeliveryFailureCaseChanged;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderShipment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

/**
 * What a shipment's delivery result does to the delivery failure cases of its order (P7a; kltn-docs 17 §4.15 steps
 * 62-67, §5.7; GT-2, GT-4, GT-30). Called by {@code OrderServiceImpl} inside the transaction that records or corrects
 * the result, under the order's row lock, after the order's rows are written (the case's trigger reads the shipment):
 *
 * <pre>
 *   a shipment DELIVERY_FAILED (driver, on-behalf, correction) ─▶ its case opens OPEN at once - the answer period
 *        counted from today (GT-4); Sales see it, and nothing later of the order is released meanwhile
 *   the shipment of a redelivery DELIVERY_FAILED again          ─▶ the same case OPEN again about it (GT-30)
 *   the shipment of a redelivery DELIVERED (with or without exceptions) ─▶ the case REDELIVERED
 *   a failure corrected away before anything was carried out    ─▶ the case CANCELLED (OUTCOME_CORRECTED)
 * </pre>
 *
 * <p>A legacy case (the D58 design) is never touched here: it keeps its own rules until it closes.</p>
 */
@Component
class FailureCaseLifecycle {

    private static final Logger log = LoggerFactory.getLogger(FailureCaseLifecycle.class);

    /** What a case closed by a correction says (ck_delivery_failure_case_decided wants a note). */
    static final String CORRECTED_NOTE = "The delivery result was corrected: the shipment did not fail";

    private final DeliveryFailureCases cases;
    private final FailedDeliveryReplyDays replyDays;
    private final OrderEventPublisher events;
    private final Clock clock;

    FailureCaseLifecycle(DeliveryFailureCases cases, FailedDeliveryReplyDays replyDays, OrderEventPublisher events,
                         Clock clock) {
        this.cases = cases;
        this.replyDays = replyDays;
        this.events = events;
        this.clock = clock;
    }

    /**
     * {@code shipmentId} of {@code order} was just recorded DELIVERY_FAILED: the redelivery of a GT case failed again
     * (GT-30) - its case OPEN again; else the shipment's own case opens, unless it has one.
     */
    void failed(Order order, UUID shipmentId, Instant at) {
        OrderShipment shipment = shipmentOf(order, shipmentId);
        if (shipment == null || shipment.status() != OrderShipmentStatus.DELIVERY_FAILED) {
            return;
        }
        Optional<DeliveryFailureCase> redelivering = cases.findByRedeliveryShipment(shipmentId).stream()
                .filter(c -> !c.legacy() && c.status() == DeliveryFailureCase.Status.REDELIVERY).findFirst();
        if (redelivering.isPresent()) {
            DeliveryFailureCase failure = redelivering.get();
            failure.redeliveryFailedAgain(shipment.failureReason() == null ? DeliveryFailureReason.OTHER
                    : shipment.failureReason(), shipment.failureNote());
            changed(cases.save(failure), order);
            log.info("Order {}: the redelivery on shipment {} failed again; its delivery failure case is OPEN again for "
                    + "Sales (answer period still to {})", order.orderNumber(), shipmentId, failure.replyDueOn());
            return;
        }
        if (cases.findByShipment(shipmentId).isPresent()) {
            return;
        }
        UUID warehouse = order.shippingWarehouseId() != null ? order.shippingWarehouseId() : order.warehouseId();
        if (warehouse == null) {
            log.warn("Order {}: shipment {} failed with no warehouse known; no delivery failure case opens",
                    order.orderNumber(), shipmentId);
            return;
        }
        Instant opened = at.truncatedTo(ChronoUnit.MICROS);
        LocalDate firstFailedOn = LocalDate.ofInstant(opened, BusinessCalendar.ZONE);
        LocalDate replyDueOn = firstFailedOn.plusDays(replyDays.of(order.id().value()).days());
        DeliveryFailureCase failure = DeliveryFailureCase.openOnFailure(Identifiers.newId(), order.id().value(),
                shipmentId, shipment.deliveryBatchId(), warehouse, shipment.failureReason() == null
                        ? DeliveryFailureReason.OTHER : shipment.failureReason(), shipment.failureNote(),
                shipment.quantities(), opened, firstFailedOn, replyDueOn);
        changed(cases.save(failure), order);
        log.info("Order {}: shipment {} failed; its delivery failure case is OPEN for Sales until {}",
                order.orderNumber(), shipmentId, replyDueOn);
    }

    /** {@code shipmentId} was delivered (in full, or with exceptions): a GT redelivery it carried arrived. */
    void delivered(Order order, UUID shipmentId, UUID by, Instant at) {
        cases.findByRedeliveryShipment(shipmentId).stream()
                .filter(c -> !c.legacy() && c.status() == DeliveryFailureCase.Status.REDELIVERY)
                .findFirst().ifPresent(failure -> {
                    failure.redeliveryArrived(by, at.truncatedTo(ChronoUnit.MICROS));
                    changed(cases.save(failure), order);
                    log.info("Order {}: the goods of its failed delivery arrived on shipment {}; case closed",
                            order.orderNumber(), shipmentId);
                });
    }

    /**
     * {@code shipmentId}'s failure is about to be corrected away (P6): its GT case closes OUTCOME_CORRECTED when nothing
     * was carried out; a decision carried out (released, or a redelivery on its way) stands, and the correction is
     * refused before anything is written ({@code DELIVERY_FAILURE_INVALID_TRANSITION}).
     */
    void requireCorrectable(UUID shipmentId) {
        cases.findByShipment(shipmentId).filter(c -> !c.legacy() && shipmentId.equals(c.failedShipmentId()))
                .filter(c -> c.status() == DeliveryFailureCase.Status.REDELIVERY)
                .ifPresent(c -> {
                    throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Shipment %s has a "
                            + "redelivery decided on its failure; withdraw it before correcting the delivery result")
                            .formatted(shipmentId));
                });
    }

    /** The failure of {@code shipmentId} was corrected away: its undecided GT case closes. */
    void correctedAway(Order order, UUID shipmentId, UUID by, Instant at) {
        cases.findByShipment(shipmentId).filter(c -> !c.legacy() && shipmentId.equals(c.failedShipmentId()))
                .filter(DeliveryFailureCase::undecided).ifPresent(failure -> {
                    failure.closeAsCorrected(CORRECTED_NOTE, by, at.truncatedTo(ChronoUnit.MICROS));
                    changed(cases.save(failure), order);
                    log.info("Order {}: the failure of shipment {} was corrected away; its case closed",
                            order.orderNumber(), shipmentId);
                });
    }

    private void changed(DeliveryFailureCase failure, Order order) {
        events.publish(new DeliveryFailureCaseChanged(Identifiers.newId(), failure.id(), order.id().value(),
                order.orderNumber().value(), order.customerId(), failure.status().name(), clock.instant()));
    }

    private static OrderShipment shipmentOf(Order order, UUID shipmentId) {
        return order.shipments().stream().filter(s -> s.id().equals(shipmentId)).findFirst().orElse(null);
    }
}
