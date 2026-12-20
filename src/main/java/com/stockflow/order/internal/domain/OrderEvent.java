package com.stockflow.order.internal.domain;

import com.stockflow.contracts.OrderCancelled;
import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderPlaced;
import com.stockflow.contracts.OrderReleased;
import com.stockflow.contracts.OrderShippingAddressChanged;
import com.stockflow.common.domain.DomainEvent;

import java.time.Instant;
import java.util.UUID;

/**
 * Envelope giving {@code contracts} records the id and timestamp {@link DomainEvent} requires.
 * Same pattern as {@code StockEvent} in inventory — see its javadoc for why the contract records
 * cannot implement the interface themselves.
 */
public sealed interface OrderEvent extends DomainEvent {

    Object payload();

    record Placed(UUID eventId, Instant occurredAt, OrderPlaced payload) implements OrderEvent {

        public Placed(OrderPlaced payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /** Delivered by the carrier, as the coordinator recorded it: payment opens the receivable (SCRUM-431). */
    record Delivered(UUID eventId, Instant occurredAt, OrderDelivered payload) implements OrderEvent {

        public Delivered(OrderDelivered payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /** Cancelled, on any path: payment, fulfillment and production follow (SCRUM-460). */
    record Cancelled(UUID eventId, Instant occurredAt, OrderCancelled payload) implements OrderEvent {

        public Cancelled(OrderCancelled payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /** The delivery address really changed (LC-DOIDC): fulfillment prints the labels of its cartons again. */
    record ShippingAddressChanged(UUID eventId, Instant occurredAt, OrderShippingAddressChanged payload)
            implements OrderEvent {

        public ShippingAddressChanged(OrderShippingAddressChanged payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /**
     * Confirmed by its contract, its payment or accounting's credit approval (flow audit L4): the coordinator chooses
     * the warehouse.
     */
    record Confirmed(UUID eventId, Instant occurredAt, com.stockflow.contracts.OrderConfirmed payload)
            implements OrderEvent {

        public Confirmed(com.stockflow.contracts.OrderConfirmed payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /** Ready to fulfil from its warehouse: released with nothing to print, or production finished. */
    record Released(UUID eventId, Instant occurredAt, OrderReleased payload) implements OrderEvent {

        public Released(OrderReleased payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /**
     * A return request moved (SCRUM-243): requested, approved, rejected, received, resolved, cancelled or expired. One
     * envelope for the contracts {@code Return*} records: the publisher only unwraps the payload, so a record per
     * contract would repeat this one without saying more.
     */
    record ReturnChanged(UUID eventId, Instant occurredAt, UUID returnRequestId, Object payload) implements OrderEvent {

        public ReturnChanged(UUID returnRequestId, Object payload) {
            this(UUID.randomUUID(), Instant.now(), returnRequestId, payload);
        }

        @Override
        public String aggregateId() {
            return returnRequestId.toString();
        }
    }

    /** The rest of a partly fulfilled order was closed: payment refunds, fulfillment stops (G4-Q3). */
    record RemainderClosed(UUID eventId, Instant occurredAt, com.stockflow.contracts.OrderRemainderClosed payload)
            implements OrderEvent {

        public RemainderClosed(com.stockflow.contracts.OrderRemainderClosed payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }

    /**
     * The units of a shipment that will not be delivered were closed and payment settled them (WF-05 X-1): a carrier's
     * return at its receipt (Q-7), or a lost shipment Sales closed (Q-12). Payment and invoicing follow after commit.
     */
    record ShipmentSettled(UUID eventId, Instant occurredAt, com.stockflow.contracts.ShipmentReturnSettled payload)
            implements OrderEvent {

        public ShipmentSettled(com.stockflow.contracts.ShipmentReturnSettled payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.orderId().toString();
        }
    }
}
