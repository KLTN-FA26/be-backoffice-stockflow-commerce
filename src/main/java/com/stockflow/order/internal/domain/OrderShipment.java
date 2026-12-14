package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One shipment of an {@link Order}, from the order's side: the units it carries and what became of it (decision
 * G4-Q3, split shipments allowed). An entity inside the aggregate; fulfillment owns the shipment itself and tells the
 * order of its handover and its outcome in the same transaction (architecture decision A1).
 *
 * <p>{@code amount} is the goods' value at the order's prices, fixed at the handover. A delivery bills nothing: the
 * customer pays the contract's installments (kltn-docs 15), and what a delivery billed under the money ledger went with
 * it (4B-10, column dropped by 4B-11).</p>
 *
 * <p>Nothing is collected on delivery (kltn-docs 09 BR-08): the carrier carries the goods, the customer pays by
 * transfer.</p>
 */
public final class OrderShipment {

    private final UUID id;
    private final Map<UUID, Integer> quantities;
    private final BigDecimal amount;
    private final Instant handedOverAt;
    private final UUID handedOverBy;
    private OrderShipmentStatus status;
    private Instant outcomeAt;
    private UUID outcomeBy;
    private DeliveryFailureReason failureReason;
    private String failureNote;
    /** G4-2a: number, parcels and carrier, as the customer reads them; null on shipments recorded before. */
    private final com.stockflow.order.api.ShipmentHandover.Carriage carriage;
    /**
     * 4B-8 (17 BR-29): the delivery batch whose cartons it carried; null for an order without a delivery schedule, or a
     * shipment handed over before batches were released one by one.
     */
    private UUID deliveryBatchId;
    /**
     * WF-05 Q-7 / Q-12, redelivery spec R1: when the units left this shipment - the return receipt of a shipment the
     * carrier brought back was confirmed (RETURNED), or Sales closed a shipment the carrier lost (DELIVERY_FAILED,
     * reason LOST). Null while the units are still the shipment's: with the carrier, with the customer, or on their way
     * back. A carrier's word alone never moves them (L-I8): until the goods are seen, a RETURNED shipment still holds
     * its units and nothing of its money moves. Whether they were also closed on their lines is
     * {@link #closedGoodsValue}: this shipment never carries them again either way, so the column is set once.
     */
    private Instant unitsClosedAt;
    /**
     * WF-05 Q-2: what the units that left with {@link #unitsClosedAt} were worth with their VAT - what payment settled
     * when they were closed on their lines. Null while the units are the shipment's, and - with
     * {@link #unitsClosedAt} set - when they are {@link #owedAgain() owed again} on the order instead of closed: a row
     * the backfill of {@code V20261217000400} marked, or a return waiting for Sales' decision (R1).
     */
    private BigDecimal closedGoodsValue;
    /**
     * WF-05 Q-19: the part of the order's shipping fee, with its VAT, payment waived when the units were closed - the
     * shipment's share of the order's goods (payment works it out; the order keeps its answer, for invoicing to
     * invoice the fee less it). Zero otherwise.
     */
    private BigDecimal shippingFeeWaived = BigDecimal.ZERO;
    /**
     * Redelivery spec G2 and D58 (9): when the shipment's path was fixed - its units left it at a return receipt
     * (either path), a lost closure, or a termination that closed goods on their way back. Set with
     * {@link #unitsClosedAt} by everything since the change; null on rows written before it, which keep the rules they
     * had: their reason stays editable, they count as done for their batch, and A1 never applies to them.
     */
    private Instant pathFixedAt;
    /**
     * Redelivery spec R1: when units owed again for Sales' decision ({@link #awaitsDecision}) stopped being owed - closed
     * with the rest by a termination, or carried by a redelivery (PR 2). Set once; null while they wait, and on rows that
     * were never owed again on this path.
     */
    private Instant owedAgainEndedAt;
    /**
     * Redelivery spec PR 2: when its units owed again left on a redelivery - {@link #owedAgainEndedAt} ended by a trip
     * rather than a termination. The goods were then delivered on this order after all, so it does not count as ended
     * undelivered ({@link #endedUndelivered}): a fully redelivered order is DELIVERED, not partly fulfilled.
     */
    private Instant redeliveredAt;
    /** P5 (09 §4.3 step 1, 21 §4.1): the Vietnam day it was delivered, whole or with exceptions; null otherwise. */
    private java.time.LocalDate deliveredOn;
    /** P5 (09 §4.3 step 4): DELIVERED_WITH_EXCEPTIONS only - the cartons the customer took, over the whole shipment. */
    private Integer receivedPackageCount;
    /** P5: DELIVERED_WITH_EXCEPTIONS only - the cartons received per order line (its quantities are units). */
    private Map<UUID, Integer> receivedCartons = Map.of();
    /**
     * P7c (17 §4.16 step 74, BR-40): DELIVERED_WITH_EXCEPTIONS only - the missing cartons per order line a reduction in
     * force took off the order. They stay this shipment's units (what it carried and what its money stood for), but
     * nothing is owed of them any more: they count as settled, as a received carton does.
     */
    private Map<UUID, Integer> reducedCartons = Map.of();
    /**
     * P7c (17 §4.16 step 74, GT-12, GT-20): DELIVERED_WITH_EXCEPTIONS only - the missing cartons per order line a make-up
     * delivery carries again. Their units leave this shipment (as a return's leave it, owed again) and are owed on the
     * order, so the make-up shipment of the same batch can carry them; the batch counts them through that shipment once
     * it is delivered.
     */
    private Map<UUID, Integer> madeUpCartons = Map.of();
    /**
     * The units a carton of each order line holds ({@code order_line.units_per_carton}, 1 for a line not ordered in
     * cartons) - given by the order, which owns its lines, so the shipment can tell its cartons from its units.
     */
    private Map<UUID, Integer> unitsPerCarton = Map.of();
    /**
     * P7c (owner 12/12/2026): when the last missing carton of this delivery with exceptions was reduced or made up -
     * the day the order counts as delivered in full from when that settles it (AFTER_DELIVERY, Q-3). Null while a
     * carton is open, and on any other shipment.
     */
    private Instant shortfallSettledAt;

    public OrderShipment(UUID id, Map<UUID, Integer> quantities, BigDecimal amount, Instant handedOverAt,
                         UUID handedOverBy, OrderShipmentStatus status, Instant outcomeAt, UUID outcomeBy,
                         DeliveryFailureReason failureReason, String failureNote) {
        this(id, quantities, amount, handedOverAt, handedOverBy, status, outcomeAt, outcomeBy, failureReason,
                failureNote, null);
    }

    public OrderShipment(UUID id, Map<UUID, Integer> quantities, BigDecimal amount, Instant handedOverAt,
                         UUID handedOverBy, OrderShipmentStatus status, Instant outcomeAt, UUID outcomeBy,
                         DeliveryFailureReason failureReason, String failureNote,
                         com.stockflow.order.api.ShipmentHandover.Carriage carriage) {
        this.carriage = carriage;
        this.id = Objects.requireNonNull(id, "id");
        this.quantities = Collections.unmodifiableMap(new LinkedHashMap<>(quantities));
        this.amount = Objects.requireNonNull(amount, "amount");
        this.handedOverAt = Objects.requireNonNull(handedOverAt, "handedOverAt");
        this.handedOverBy = handedOverBy;
        this.status = Objects.requireNonNull(status, "status");
        this.outcomeAt = outcomeAt;
        this.outcomeBy = outcomeBy;
        this.failureReason = failureReason;
        this.failureNote = failureNote;
    }

    static OrderShipment handedOver(UUID id, Map<UUID, Integer> quantities, BigDecimal amount, Instant at, UUID by,
                                    com.stockflow.order.api.ShipmentHandover.Carriage carriage, UUID deliveryBatchId) {
        OrderShipment shipment = new OrderShipment(id, quantities, amount, at, by, OrderShipmentStatus.HANDED_OVER,
                null, null, null, null, carriage);
        shipment.deliveryBatchId = deliveryBatchId;
        return shipment;
    }

    /** Rehydration of when its units were closed (WF-05 Q-7 / Q-12); null: they are still the shipment's. */
    public OrderShipment restoreUnitsClosed(Instant at) {
        this.unitsClosedAt = at;
        return this;
    }

    /** Rehydration of what its closed units were worth and the shipping fee waived with them (WF-05 Q-2, Q-19). */
    public OrderShipment restoreClosedMoney(BigDecimal goodsValue, BigDecimal feeWaived) {
        this.closedGoodsValue = goodsValue;
        this.shippingFeeWaived = feeWaived == null ? BigDecimal.ZERO : feeWaived;
        return this;
    }

    /** Rehydration of {@link #pathFixedAt} and {@link #owedAgainEndedAt}. */
    public OrderShipment restoreDecisionFacts(Instant pathFixed, Instant owedAgainEnded) {
        this.pathFixedAt = pathFixed;
        this.owedAgainEndedAt = owedAgainEnded;
        return this;
    }

    /** Rehydration of {@link #redeliveredAt}. */
    public OrderShipment restoreRedelivered(Instant redelivered) {
        this.redeliveredAt = redelivered;
        return this;
    }

    /** Redelivery spec PR 2: its units owed again left on a redelivery handed over at {@code at}. */
    void redelivered(Instant at) {
        endOwedAgain(at);
        this.redeliveredAt = at;
    }

    /** Rehydration of the batch it carried (4B-8). */
    public OrderShipment restoreDeliveryBatch(UUID batchId) {
        this.deliveryBatchId = batchId;
        return this;
    }

    /** @return false when it already was delivered */
    boolean delivered(Instant at, UUID by) {
        if (status == OrderShipmentStatus.DELIVERED) {
            return false;
        }
        // Its units left it: a lost shipment Sales closed - off the order, their money settled (Q-12) - or goods back
        // in the warehouse, owed again on the order (R1). Delivering it now would hand the customer goods this shipment
        // no longer carries; a redelivery is a new shipment.
        if (unitsClosedAt != null) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s gave up its units "
                    + "at %s: it is not delivered on this order any more").formatted(id, unitsClosedAt));
        }
        move(OrderShipmentStatus.DELIVERED);
        this.outcomeAt = at;
        this.outcomeBy = by;
        this.deliveredOn = com.stockflow.common.domain.BusinessCalendar.date(at);
        return true;
    }

    /**
     * Delivered with exceptions (09 §4.3 step 4, BR-46; P5): the customer took {@code receivedPackageCount} cartons,
     * {@code receivedCartons} of them per line, on {@code deliveredOn}. Only from HANDED_OVER; the same again changes
     * nothing.
     *
     * @return false when it already was
     */
    boolean deliveredWithExceptions(int receivedPackageCount, Map<UUID, Integer> receivedCartons,
                                    java.time.LocalDate deliveredOn, Instant at, UUID by) {
        if (status == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            return false;
        }
        if (receivedPackageCount < 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Shipment %s delivered with exceptions: at least "
                    + "one carton received (09 BR-46)").formatted(id));
        }
        move(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS);
        this.outcomeAt = at;
        this.outcomeBy = by;
        this.deliveredOn = Objects.requireNonNull(deliveredOn, "deliveredOn");
        this.receivedPackageCount = receivedPackageCount;
        this.receivedCartons = Map.copyOf(receivedCartons);
        return true;
    }

    /** Rehydration of the delivery day and the cartons received (P5). */
    public OrderShipment restoreReceived(java.time.LocalDate deliveredOn, Integer receivedPackageCount,
                                         Map<UUID, Integer> receivedCartons) {
        this.deliveredOn = deliveredOn;
        this.receivedPackageCount = receivedPackageCount;
        this.receivedCartons = receivedCartons == null ? Map.of() : Map.copyOf(receivedCartons);
        return this;
    }

    public java.time.LocalDate deliveredOn() { return deliveredOn; }
    public Integer receivedPackageCount() { return receivedPackageCount; }
    /** The cartons received per order line; empty unless delivered with exceptions. */
    public Map<UUID, Integer> receivedCartons() { return receivedCartons; }
    /** P7c: the missing cartons per line reduced off the order; empty unless delivered with exceptions. */
    public Map<UUID, Integer> reducedCartons() { return reducedCartons; }
    /** P7c: the missing cartons per line a make-up delivery carries again; empty unless delivered with exceptions. */
    public Map<UUID, Integer> madeUpCartons() { return madeUpCartons; }

    /** Rehydration of how its shortfall was settled (P7c): the cartons reduced and made up per line. */
    public OrderShipment restoreShortfallSettled(Map<UUID, Integer> reduced, Map<UUID, Integer> madeUp) {
        this.reducedCartons = positive(reduced);
        this.madeUpCartons = positive(madeUp);
        return this;
    }

    /** Rehydration of {@link #shortfallSettledAt}. */
    public OrderShipment restoreShortfallSettledAt(Instant at) {
        this.shortfallSettledAt = at;
        return this;
    }

    public Instant shortfallSettledAt() { return shortfallSettledAt; }

    /** The order's lines' units per carton, so cartons and units can be told apart (P7c). */
    void knowCartons(Map<UUID, Integer> perCarton) {
        this.unitsPerCarton = Map.copyOf(perCarton);
    }

    private int perCarton(UUID orderLineId) {
        Integer units = unitsPerCarton.get(orderLineId);
        return units == null || units <= 0 ? 1 : units;
    }

    /** The whole cartons of {@code orderLineId} it carried. */
    public int carriedCartons(UUID orderLineId) {
        return quantityOf(orderLineId) / perCarton(orderLineId);
    }

    /**
     * P7c (BR-40): the cartons of {@code orderLineId} still owed by this delivery with exceptions - carried, less those
     * received, reduced and made up. 0 on any other shipment.
     */
    public int openShortfall(UUID orderLineId) {
        if (status != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            return 0;
        }
        return Math.max(0, carriedCartons(orderLineId) - receivedCartons.getOrDefault(orderLineId, 0)
                - reducedCartons.getOrDefault(orderLineId, 0) - madeUpCartons.getOrDefault(orderLineId, 0));
    }

    /** Whether a carton of this delivery with exceptions is still neither received, reduced nor made up (BR-40). */
    public boolean shortfallOpen() {
        return quantities.keySet().stream().anyMatch(line -> openShortfall(line) > 0);
    }

    /**
     * The units of {@code orderLineId} it still holds (WF-05 Q-7, P7c): none once its units left it, and those a make-up
     * delivery carries again are not its own any more. What the order counts as shipped.
     */
    public int heldUnitsOf(UUID orderLineId) {
        if (!holdsUnits()) {
            return 0;
        }
        return quantityOf(orderLineId) - madeUpCartons.getOrDefault(orderLineId, 0) * perCarton(orderLineId);
    }

    /**
     * What the units it still holds are worth (P7c): its amount, less the share of the units a make-up delivery carries
     * again - that share goes with them, to the make-up shipment ({@code Order.worthWith}), so the order's shipments
     * still add up to its goods. Rounded to the dong.
     */
    public BigDecimal heldAmount() {
        int total = quantities.values().stream().mapToInt(Integer::intValue).sum();
        int held = heldUnits();
        if (held == total || total == 0) {
            return amount;
        }
        return amount.multiply(BigDecimal.valueOf(held)).divide(BigDecimal.valueOf(total), 0,
                java.math.RoundingMode.HALF_UP);
    }

    /** The units it holds over all its lines ({@link #heldUnitsOf}). */
    public int heldUnits() {
        return quantities.keySet().stream().mapToInt(this::heldUnitsOf).sum();
    }

    /**
     * The units it delivered for good (BR-40, P7c): every unit of a DELIVERED shipment; of a delivery with exceptions,
     * those received and those reduced off the order (owed to nobody); nothing of anything else. Units made up are
     * delivered by the make-up shipment, and count there.
     */
    public int deliveredUnits() {
        return switch (status) {
            case DELIVERED -> quantities.values().stream().mapToInt(Integer::intValue).sum();
            case DELIVERED_WITH_EXCEPTIONS -> quantities.keySet().stream().mapToInt(line -> Math.min(quantityOf(line),
                    (receivedCartons.getOrDefault(line, 0) + reducedCartons.getOrDefault(line, 0))
                            * perCarton(line))).sum();
            default -> 0;
        };
    }

    /**
     * Whether it delivered and nothing of it is owed any more: DELIVERED, or a delivery with exceptions whose every
     * missing carton was reduced or made up (P7c, BR-40 "phần thiếu đã xử lý xong bằng bớt / giao bù").
     */
    public boolean deliveredSettled() {
        return status == OrderShipmentStatus.DELIVERED
                || status == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS && !shortfallOpen();
    }

    /**
     * Reduces {@code cartons} missing cartons per line off the order (17 §4.16 step 74). Never more than a line has
     * open; final - a reduction is not given back (GT-43, 14/12/2026).
     */
    void reduceShortfall(Map<UUID, Integer> cartons, Instant at) {
        if (cartons.values().stream().anyMatch(c -> c < 0)) {
            throw new IllegalArgumentException("A reduction is carried out once; it is not taken back");
        }
        this.reducedCartons = settle(reducedCartons, cartons, "reduced");
        followSettled(at);
    }

    /** Leaves {@code cartons} missing cartons per line owed again, for a make-up delivery to carry (P7c). */
    void makeUpShortfall(Map<UUID, Integer> cartons, Instant at) {
        if (cartons.values().stream().anyMatch(c -> c < 0)) {
            throw new IllegalArgumentException("A make-up is carried out once; it is not taken back");
        }
        this.madeUpCartons = settle(madeUpCartons, cartons, "made up");
        followSettled(at);
    }

    /**
     * Owner decision 12/12/2026: a make-up cancelled by a closure of the rest - its cartons move from made up (owed
     * again) to reduced (owed to nobody); the shortfall stays settled.
     */
    void cancelMakeUp(Map<UUID, Integer> cartons, Instant at) {
        Map<UUID, Integer> back = new LinkedHashMap<>();
        cartons.forEach((line, count) -> back.put(line, -count));
        Map<UUID, Integer> madeUp = new LinkedHashMap<>(madeUpCartons);
        back.forEach((line, count) -> madeUp.merge(line, count, Integer::sum));
        if (madeUp.values().stream().anyMatch(c -> c < 0)) {
            throw new IllegalArgumentException("Shipment " + id + " has no such cartons made up");
        }
        Map<UUID, Integer> reduced = new LinkedHashMap<>(reducedCartons);
        cartons.forEach((line, count) -> reduced.merge(line, count, Integer::sum));
        this.madeUpCartons = positive(madeUp);
        this.reducedCartons = positive(reduced);
        // Delivered in full as of the cancellation now, not of the make-up's execution (owner 12/12/2026, Q-3).
        this.shortfallSettledAt = Objects.requireNonNull(at, "at");
    }

    /** The moment the shortfall closed, kept while it stays closed; gone while one is open. */
    private void followSettled(Instant at) {
        if (shortfallOpen()) {
            this.shortfallSettledAt = null;
        } else if (shortfallSettledAt == null) {
            this.shortfallSettledAt = Objects.requireNonNull(at, "at");
        }
    }

    private Map<UUID, Integer> settle(Map<UUID, Integer> current, Map<UUID, Integer> change, String what) {
        if (status != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s is %s: only the "
                    + "missing cartons of a delivery with exceptions are %s").formatted(id, status, what));
        }
        Map<UUID, Integer> next = new LinkedHashMap<>(current);
        for (Map.Entry<UUID, Integer> e : change.entrySet()) {
            if (!quantities.containsKey(e.getKey())) {
                throw new IllegalArgumentException("Shipment " + id + " carried no line " + e.getKey());
            }
            int now = next.getOrDefault(e.getKey(), 0) + e.getValue();
            if (now < 0 || e.getValue() > openShortfall(e.getKey())) {
                throw new BusinessException(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE, ("Shipment %s has %d carton(s) of "
                        + "line %s still missing; %d cannot be %s").formatted(id, openShortfall(e.getKey()),
                        e.getKey(), e.getValue(), what));
            }
            next.put(e.getKey(), now);
        }
        return positive(next);
    }

    private static Map<UUID, Integer> positive(Map<UUID, Integer> cartons) {
        if (cartons == null || cartons.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> kept = new LinkedHashMap<>();
        cartons.forEach((line, count) -> {
            if (count != null && count > 0) {
                kept.put(line, count);
            }
        });
        return Collections.unmodifiableMap(kept);
    }

    /** @return false when it already failed */
    boolean failed(DeliveryFailureReason reason, String note, Instant at, UUID by) {
        if (status == OrderShipmentStatus.DELIVERY_FAILED) {
            return false;
        }
        move(OrderShipmentStatus.DELIVERY_FAILED);
        this.failureReason = Objects.requireNonNull(reason, "reason");
        this.failureNote = note;
        this.outcomeAt = at;
        this.outcomeBy = by;
        return true;
    }

    /**
     * A delivery the carrier reported wrongly, corrected by the warehouse manager (09 §4.3 step 5, E17): DELIVERED →
     * DELIVERY_FAILED.
     *
     * @return false when it already failed
     */
    boolean correctedToFailed(DeliveryFailureReason reason, String note, Instant at, UUID by) {
        if (status == OrderShipmentStatus.DELIVERY_FAILED) {
            return false;
        }
        if (!status.correctableTo(OrderShipmentStatus.DELIVERY_FAILED)) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION,
                    "Shipment %s is %s: only a delivery is corrected to a failure".formatted(id, status));
        }
        requireNothingSettled();
        this.status = OrderShipmentStatus.DELIVERY_FAILED;
        this.failureReason = Objects.requireNonNull(reason, "reason");
        this.failureNote = note;
        this.outcomeAt = at;
        this.outcomeBy = by;
        this.deliveredOn = null;
        clearReceived();
        return true;
    }

    /**
     * P6 (09 §5.1): a delivery with exceptions corrected to a delivery of every carton - the same delivery, so it keeps
     * its time and day; the cartons received per line go (every carton was).
     *
     * @return false when it already was delivered
     */
    boolean correctedToDelivered(UUID by) {
        if (status == OrderShipmentStatus.DELIVERED) {
            return false;
        }
        if (status != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s is %s: a failure "
                    + "corrected to a delivery is delivered as any").formatted(id, status));
        }
        requireNothingSettled();
        this.status = OrderShipmentStatus.DELIVERED;
        this.outcomeBy = by;
        clearReceived();
        return true;
    }

    /**
     * P6 (09 §4.3 step 10, §5.1): corrected to a delivery with exceptions - from a delivery of every carton, from a
     * failure (the customer took some after all), or a delivery with exceptions whose cartons changed - with the
     * cartons received now. A delivery keeps its day; a failure takes the day it is now said to have been delivered.
     *
     * @return false when the shipment already is so, with these cartons
     */
    boolean correctedToExceptions(int receivedPackageCount, Map<UUID, Integer> receivedCartons,
                                  java.time.LocalDate deliveredOn, Instant at, UUID by) {
        if (!status.correctableTo(OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS)) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s is %s: it has no "
                    + "delivery result to correct").formatted(id, status));
        }
        if (receivedPackageCount < 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Shipment %s delivered with exceptions: at least "
                    + "one carton received (09 BR-46)").formatted(id));
        }
        Map<UUID, Integer> received = Map.copyOf(receivedCartons);
        // P7c, GT-43: the cartons reduced or made up stay so - both are final; a correction may not say more were
        // received than that leaves of a line.
        for (Map.Entry<UUID, Integer> got : received.entrySet()) {
            int settled = reducedCartons.getOrDefault(got.getKey(), 0) + madeUpCartons.getOrDefault(got.getKey(), 0);
            if (settled > 0 && got.getValue() + settled > carriedCartons(got.getKey())) {
                throw settledInPlace();
            }
        }
        if (status == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                && Objects.equals(this.receivedPackageCount, receivedPackageCount)
                && this.receivedCartons.equals(received)) {
            return false;
        }
        if (status == OrderShipmentStatus.DELIVERY_FAILED) {
            if (unitsClosedAt != null) {
                throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s gave up its "
                        + "units at %s: it is not delivered on this order any more").formatted(id, unitsClosedAt));
            }
            this.outcomeAt = at;
            this.deliveredOn = Objects.requireNonNull(deliveredOn, "deliveredOn");
            this.failureReason = null;
            this.failureNote = null;
        }
        this.status = OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS;
        this.outcomeBy = by;
        this.receivedPackageCount = receivedPackageCount;
        this.receivedCartons = received;
        return true;
    }

    /** P7c: a shipment whose shortfall was reduced or made up keeps its result (GT-43: both are final). */
    private void requireNothingSettled() {
        if (!reducedCartons.isEmpty() || !madeUpCartons.isEmpty()) {
            throw settledInPlace();
        }
    }

    private BusinessException settledInPlace() {
        return new BusinessException(ErrorCode.SHORTFALL_REDUCTION_IN_PLACE, ("Shipment %s has missing cartons reduced "
                + "off the order or made up; a reduction or a make-up carried out is final (GT-43), so its delivery "
                + "is no longer corrected that way").formatted(id));
    }

    private void clearReceived() {
        this.receivedPackageCount = null;
        this.receivedCartons = Map.of();
    }

    /**
     * The warehouse manager learnt the real reason a delivery failed (kltn-docs 09 edge "hoàn hàng khi còn Handed Over
     * ... Quản lý kho sửa lý do thất bại nếu biết lý do thật"): the reason and note of a failed or returned shipment.
     *
     * @return false when they are the ones recorded
     */
    boolean correctFailureReason(DeliveryFailureReason reason, String note) {
        if (status != OrderShipmentStatus.DELIVERY_FAILED && status != OrderShipmentStatus.RETURNED) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION,
                    "Shipment %s is %s: only a failed delivery has a reason to correct".formatted(id, status));
        }
        // Redelivery spec G2: once the path is fixed - the units left the shipment at its receipt, a lost closure or a
        // termination - the reason has chosen how its money went, and its case copied it. A change now would make the
        // shipment say one path while its money took the other. Rows from before the change (pathFixedAt null) keep the
        // edits they had (D58 (9)). tg_order_shipment_reason_locked says it again.
        if (pathFixedAt != null) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s gave up its units "
                    + "at %s: its failure reason stays as it was").formatted(id, unitsClosedAt));
        }
        Objects.requireNonNull(reason, "reason");
        // Review m6 / stock m3: once the carrier reported it back, the path is chosen by its reason - LOST / DAMAGED
        // settle at the receipt, anything else waits for Sales, and its case is open from the report. A correction may
        // say more precisely what happened within one path, never move it to the other: that would let the warehouse
        // decide whether money moves, before or after the goods are seen.
        if (status == OrderShipmentStatus.RETURNED && holdsUnits()
                && carriersFault(reason) != carriersFault(failureReason)) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION, ("Shipment %s came back as %s: a "
                    + "correction stays on the same side of LOST / DAMAGED").formatted(id,
                    failureReason == null ? "no reason" : failureReason));
        }
        if (reason == failureReason && Objects.equals(note, failureNote)) {
            return false;
        }
        this.failureReason = reason;
        this.failureNote = note;
        return true;
    }

    /** LOST and DAMAGED: the carrier's own failures, settled at the receipt. */
    private static boolean carriersFault(DeliveryFailureReason reason) {
        return reason != null && !reason.waitsForSalesDecision();
    }

    /** @return false when it already came back */
    boolean returned(Instant at, UUID by) {
        if (status == OrderShipmentStatus.RETURNED) {
            return false;
        }
        move(OrderShipmentStatus.RETURNED);
        this.outcomeAt = at;
        this.outcomeBy = by;
        return true;
    }

    private void move(OrderShipmentStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION,
                    "Shipment %s is %s and cannot become %s".formatted(id, status, target));
        }
        this.status = target;
    }

    /** The units of {@code orderLineId} in this shipment; 0 when it carries none. */
    int quantityOf(UUID orderLineId) {
        return quantities.getOrDefault(orderLineId, 0);
    }

    public boolean isReturned() {
        return status == OrderShipmentStatus.RETURNED;
    }

    /**
     * Closes the shipment's units (WF-05 Q-7 / Q-12): from now on they are not the shipment's, and the order counts
     * them closed on their lines. Only a shipment that came back or failed.
     *
     * @return false when they were closed already
     */
    boolean closeUnits(Instant at) {
        if (unitsClosedAt != null) {
            return false;
        }
        if (status != OrderShipmentStatus.RETURNED && status != OrderShipmentStatus.DELIVERY_FAILED) {
            throw new BusinessException(ErrorCode.ORDER_SHIPMENT_INVALID_TRANSITION,
                    "Shipment %s is %s: only a shipment not delivered has its units closed".formatted(id, status));
        }
        this.unitsClosedAt = Objects.requireNonNull(at, "at");
        this.pathFixedAt = at;
        return true;
    }

    /**
     * The return receipt of a shipment brought back for a reason Sales decide (redelivery spec R1): its units leave it
     * - this shipment never carries them again, whatever Sales decide - but are not closed on their lines and nothing
     * is settled: they are owed again on the order ({@link #owedAgain}) until Sales terminate (a closure of the rest
     * closes them, with its fee) or deliver them again on a new shipment. {@link #closedGoodsValue} stays null, which is
     * what tells this from a closure. {@code check_order_shipment_units_closed} says it again.
     *
     * @throws IllegalStateException for a shipment not RETURNED, not holding its units, or brought back for LOST or
     *         DAMAGED - the carrier's, which the receipt settles ({@code Order.closeReturnedShipment})
     */
    void releaseUnitsForDecision(Instant at) {
        // P7c (17 §4.15 step 64, "Chấm dứt ... ghi được từ khi ca mở, kể cả khi hàng chưa về"): a shipment the driver
        // recorded DELIVERY_FAILED is on its way back until its receipt makes it RETURNED; a termination before then
        // takes its units in the same way.
        if (status != OrderShipmentStatus.RETURNED && status != OrderShipmentStatus.DELIVERY_FAILED || !holdsUnits()
                || failureReason != null && !failureReason.waitsForSalesDecision()) {
            throw new IllegalStateException(("Shipment %s is %s%s%s: only a shipment brought back for a reason Sales "
                    + "decide, its units still on it, has them owed again").formatted(id, status,
                    failureReason == null ? "" : " (" + failureReason + ")", holdsUnits() ? "" : ", units gone"));
        }
        this.unitsClosedAt = Objects.requireNonNull(at, "at");
        this.pathFixedAt = at;
    }

    /**
     * Its units, owed again for Sales' decision, are no longer owed: a termination closed them with the rest, or a
     * redelivery carried them (PR 2). A closure makes it done for its batch; units carried again count through the
     * redelivery shipment instead, once it is delivered (review M3).
     */
    void endOwedAgain(Instant at) {
        if (!awaitsDecision()) {
            throw new IllegalStateException("Shipment " + id + ": only units owed again for a decision stop being owed");
        }
        this.owedAgainEndedAt = Objects.requireNonNull(at, "at");
    }

    /**
     * Redelivery spec R1: its units were left owed again by its own return receipt (or a termination before it), and
     * Sales have not ended that yet. Rows backfilled before the change are {@link #owedAgain} but not this: they keep
     * the rules they had.
     */
    public boolean awaitsDecision() {
        return pathFixedAt != null && owedAgain() && owedAgainEndedAt == null;
    }

    /** Owed again on this path at some time - waiting, or ended by a decision. */
    public boolean owedAgainForDecision() {
        return pathFixedAt != null && owedAgain();
    }

    /** What the closure of its units settled (WF-05 Q-2): their value with VAT. */
    void recordClosedValue(BigDecimal goodsValue) {
        if (unitsClosedAt == null || goodsValue.signum() < 0) {
            throw new IllegalStateException("Shipment " + id + ": only closed units carry a value, zero or more");
        }
        this.closedGoodsValue = goodsValue;
    }

    /** The share of the shipping fee payment waived with its closed units (WF-05 Q-19); once, in the closure's unit. */
    void recordShippingFeeWaived(BigDecimal waived) {
        if (unitsClosedAt == null || waived.signum() < 0 || shippingFeeWaived.signum() != 0) {
            throw new IllegalStateException("Shipment " + id + ": a waiver is recorded once, on closed units, zero or "
                    + "more");
        }
        this.shippingFeeWaived = waived;
    }

    /**
     * Whether the shipment still holds its units - with the carrier, with the customer, or on their way back after
     * the carrier reported it returned and before its receipt is confirmed. What the order counts as shipped.
     */
    public boolean holdsUnits() {
        return unitsClosedAt == null;
    }

    /**
     * Its units left it without being closed on their lines: they are owed again on the order, for Sales to decide. Two
     * kinds of row have it. The backfill of {@code V20261217000400} marked every shipment RETURNED at that time as of
     * its outcome, with no value, because before Q-7 such a shipment's units were owed again until Sales decided (Q-13,
     * BE-16). And since redelivery spec R1 a return receipt for any reason but LOST or DAMAGED does the same
     * ({@link #releaseUnitsForDecision}). Every closure - a carrier-path receipt, a lost shipment closed (Q-12) -
     * records what it settled ({@link #recordClosedValue}, zero or more, never null). So the value missing is what tells
     * units owed again from units Sales closed as lost that the carrier later brought back (audit r2 lifecycle M-3): the
     * first wait for a decision, the second are owed to nobody.
     */
    public boolean owedAgain() {
        return unitsClosedAt != null && closedGoodsValue == null;
    }

    /** The carrier reported it back and its return receipt is not confirmed yet: its units wait for that (Q-7). */
    public boolean awaitingReturnReceipt() {
        return status == OrderShipmentStatus.RETURNED && unitsClosedAt == null;
    }

    /**
     * Its goods will not be delivered on this order: it came back (RETURNED), or it failed and Sales closed it as lost.
     * What makes an order whose other shipments arrived partly fulfilled rather than delivered.
     */
    public boolean endedUndelivered() {
        return (status == OrderShipmentStatus.RETURNED || unitsClosedAt != null) && redeliveredAt == null;
    }

    /**
     * Still to be decided: in transit, failed and neither delivered again, brought back nor closed as lost - or
     * delivered with exceptions (P5) while a refused or missing carton is neither reduced nor made up (P7c, BR-40), so
     * the order's deliveries are not over and it is not delivered in full while it stands.
     */
    public boolean pending() {
        return status == OrderShipmentStatus.HANDED_OVER
                || status == OrderShipmentStatus.DELIVERY_FAILED && unitsClosedAt == null
                || status == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS && shortfallOpen();
    }

    public Instant pathFixedAt() { return pathFixedAt; }
    public Instant owedAgainEndedAt() { return owedAgainEndedAt; }
    /** When its units owed again left on a redelivery; null otherwise. */
    public Instant redeliveredAt() { return redeliveredAt; }
    public UUID id() { return id; }
    public Map<UUID, Integer> quantities() { return quantities; }
    public BigDecimal amount() { return amount; }
    public Instant handedOverAt() { return handedOverAt; }
    public UUID handedOverBy() { return handedOverBy; }
    public OrderShipmentStatus status() { return status; }
    public Instant outcomeAt() { return outcomeAt; }
    public UUID outcomeBy() { return outcomeBy; }
    public DeliveryFailureReason failureReason() { return failureReason; }
    public String failureNote() { return failureNote; }
    public com.stockflow.order.api.ShipmentHandover.Carriage carriage() { return carriage; }
    public UUID deliveryBatchId() { return deliveryBatchId; }
    public Instant unitsClosedAt() { return unitsClosedAt; }
    /** What its closed units were worth with VAT; null while they are not closed, or on a row closed before WF-05. */
    public BigDecimal closedGoodsValue() { return closedGoodsValue; }
    /** The part of the order's shipping fee waived when its units were closed (Q-19); zero otherwise. */
    public BigDecimal shippingFeeWaived() { return shippingFeeWaived; }
}
