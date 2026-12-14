package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@code ordering.order_shipment}: one shipment of an order as the order knows it (G3-2, split shipments). The id is
 * fulfillment's shipment id. The units it carries ({@code ordering.order_shipment_line}) are written once, at the
 * handover; status and outcome change after.
 */
@Entity
@Table(name = "order_shipment", schema = "ordering")
public class OrderShipmentJpaEntity extends BaseEntity {

    @Column(name = "order_id", nullable = false, updatable = false)
    private UUID orderId;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "order_shipment_line", schema = "ordering",
            joinColumns = @JoinColumn(name = "shipment_id"))
    @MapKeyColumn(name = "order_line_id")
    @Column(name = "quantity", nullable = false)
    private Map<UUID, Integer> quantities = new LinkedHashMap<>();

    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private OrderShipmentStatus status;

    /** P5 (21 §4.1): the Vietnam day it was delivered, whole or with exceptions. */
    @Column(name = "delivered_on")
    private java.time.LocalDate deliveredOn;

    /**
     * P5 (09 §4.3 step 4): DELIVERED_WITH_EXCEPTIONS only - the cartons the customer took. The cartons per line are
     * {@code order_shipment_line.received_cartons}, written by {@code OrderRepositoryAdapter} (the lines' collection maps
     * their units only).
     */
    @Column(name = "received_package_count")
    private Integer receivedPackageCount;

    @Column(name = "handed_over_at", nullable = false, updatable = false)
    private Instant handedOverAt;

    @Column(name = "handed_over_by", updatable = false)
    private UUID handedOverBy;

    @Column(name = "outcome_at")
    private Instant outcomeAt;

    @Column(name = "outcome_by")
    private UUID outcomeBy;

    /**
     * WF-05 Q-7 / Q-12: when the shipment's units stopped travelling with it - closed on their lines when the return
     * receipt of a shipment the carrier brought back was confirmed, or when Sales closed a lost shipment. Null while
     * the units are still the shipment's. Set once ({@code tg_order_shipment_units_closed}).
     */
    @Column(name = "units_closed_at")
    private Instant unitsClosedAt;

    /** WF-05 Q-2: what the closed units were worth with VAT; null while open (or closed before WF-05). */
    @Column(name = "closed_goods_value", precision = 19, scale = 4)
    private BigDecimal closedGoodsValue;

    /** WF-05 Q-19: the part of the order's shipping fee payment waived when the units were closed; 0 otherwise. */
    @Column(name = "shipping_fee_waived", nullable = false, precision = 19, scale = 4)
    private BigDecimal shippingFeeWaived = BigDecimal.ZERO;

    /**
     * Redelivery spec G2: when the return receipt (or a lost closure, or a termination) fixed the shipment's path -
     * set with {@link #unitsClosedAt} by everything written since V20270202000100, null on older rows, which keep their
     * old rules (D58 (9)).
     */
    @Column(name = "path_fixed_at")
    private Instant pathFixedAt;

    /** Redelivery spec R1: when units owed again for Sales' decision stopped being owed (termination, redelivery). */
    @Column(name = "owed_again_ended_at")
    private Instant owedAgainEndedAt;

    /** Redelivery spec PR 2: when its units owed again left on a redelivery. */
    @Column(name = "redelivered_at")
    private Instant redeliveredAt;

    /** P7c: when the last missing carton of a delivery with exceptions was reduced or made up; null otherwise. */
    @Column(name = "shortfall_settled_at")
    private Instant shortfallSettledAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_reason", length = 24)
    private DeliveryFailureReason failureReason;

    @Column(name = "failure_note", length = 500)
    private String failureNote;

    /** G4-2a: what the customer portal shows of the shipment, written once at the handover. */
    @Column(name = "shipment_code", updatable = false, length = 48)
    private String shipmentCode;

    @Column(name = "package_count", updatable = false)
    private Integer packageCount;

    protected OrderShipmentJpaEntity() {
    }

    /** 4B-8: the delivery batch it carried; written once, with the shipment. */
    @Column(name = "delivery_batch_id", updatable = false)
    private UUID deliveryBatchId;

    public OrderShipmentJpaEntity withDeliveryBatch(UUID batchId) {
        this.deliveryBatchId = batchId;
        return this;
    }

    public UUID getDeliveryBatchId() { return deliveryBatchId; }

    public OrderShipmentJpaEntity withCarriage(com.stockflow.order.api.ShipmentHandover.Carriage carriage) {
        if (carriage != null) {
            this.shipmentCode = carriage.shipmentCode();
            this.packageCount = carriage.packageCount();
        }
        return this;
    }

    /** Null for a shipment recorded before G4-2a. */
    public com.stockflow.order.api.ShipmentHandover.Carriage getCarriage() {
        return shipmentCode == null && packageCount == null ? null
                : new com.stockflow.order.api.ShipmentHandover.Carriage(shipmentCode,
                        packageCount == null ? 0 : packageCount);
    }

    public OrderShipmentJpaEntity(UUID id, UUID orderId, Map<UUID, Integer> quantities, BigDecimal amount,
                                  Instant handedOverAt, UUID handedOverBy) {
        super(id);
        this.orderId = orderId;
        this.quantities = new LinkedHashMap<>(quantities);
        this.amount = amount;
        this.handedOverAt = handedOverAt;
        this.handedOverBy = handedOverBy;
    }

    public void apply(OrderShipmentStatus status, Instant outcomeAt, UUID outcomeBy, DeliveryFailureReason failureReason,
                      String failureNote) {
        this.status = status;
        this.outcomeAt = outcomeAt;
        this.outcomeBy = outcomeBy;
        this.failureReason = failureReason;
        this.failureNote = failureNote;
    }

    public void applyUnitsClosed(Instant at, BigDecimal goodsValue, BigDecimal feeWaived) {
        this.unitsClosedAt = at;
        this.closedGoodsValue = goodsValue;
        this.shippingFeeWaived = feeWaived == null ? BigDecimal.ZERO : feeWaived;
    }

    /** Redelivery spec G2 and R1: when the path was fixed, and when units owed again stopped being owed. */
    public void applyDecisionFacts(Instant pathFixed, Instant owedAgainEnded) {
        this.pathFixedAt = pathFixed;
        this.owedAgainEndedAt = owedAgainEnded;
    }

    /** Redelivery spec PR 2: when its units owed again left on a redelivery. */
    public void applyRedelivered(Instant redelivered) {
        this.redeliveredAt = redelivered;
    }

    public Instant getRedeliveredAt() { return redeliveredAt; }

    public void applyShortfallSettled(Instant settled) {
        this.shortfallSettledAt = settled;
    }

    public Instant getShortfallSettledAt() { return shortfallSettledAt; }

    /** P5: the delivery day and, delivered with exceptions, the cartons received. */
    public void applyReceived(java.time.LocalDate deliveredOn, Integer receivedPackageCount) {
        this.deliveredOn = deliveredOn;
        this.receivedPackageCount = receivedPackageCount;
    }

    public java.time.LocalDate getDeliveredOn() { return deliveredOn; }
    public Integer getReceivedPackageCount() { return receivedPackageCount; }

    public Instant getPathFixedAt() { return pathFixedAt; }
    public Instant getOwedAgainEndedAt() { return owedAgainEndedAt; }
    public Instant getUnitsClosedAt() { return unitsClosedAt; }
    public BigDecimal getClosedGoodsValue() { return closedGoodsValue; }
    public BigDecimal getShippingFeeWaived() { return shippingFeeWaived; }

    public UUID getOrderId() { return orderId; }
    public Map<UUID, Integer> getQuantities() { return quantities; }
    public BigDecimal getAmount() { return amount; }
    public OrderShipmentStatus getStatus() { return status; }
    public Instant getHandedOverAt() { return handedOverAt; }
    public UUID getHandedOverBy() { return handedOverBy; }
    public Instant getOutcomeAt() { return outcomeAt; }
    public UUID getOutcomeBy() { return outcomeBy; }
    public DeliveryFailureReason getFailureReason() { return failureReason; }
    public String getFailureNote() { return failureNote; }
}
