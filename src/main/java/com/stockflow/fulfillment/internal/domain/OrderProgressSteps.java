package com.stockflow.fulfillment.internal.domain;

import com.stockflow.order.api.OrderBatchProgress;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The ten steps of a delivery batch (quote rework plan §8.2; LUONG-NGHIEP-VU §7.2): contract, payment, production,
 * receiving, picking, carton check, vehicle, the vehicle leaving, on its way, delivered - each with when it happened,
 * when it is expected, who holds it while it waits, and why it is stuck. Pure: the order module's facts
 * ({@link OrderBatchProgress}) and fulfillment's own come in, the steps go out.
 *
 * <p>Each step is judged on its own facts, not by its place in the line: the money due before delivery is reached at
 * the release and is often paid after the goods were produced, so two steps may wait at once. A step is
 * <ul>
 *   <li>{@code DONE} with the moment it was done ({@code at}); a step a later step of the warehouse's chain has passed
 *       is done too, with no moment when its own fact is missing (a trip of before, a whole-order handover);</li>
 *   <li>{@code CURRENT} while it waits, {@code at} since when when that is known, with its holder;</li>
 *   <li>{@code TODO} before that;</li>
 *   <li>{@code SKIPPED} when the batch does not need it (nothing to pay before delivery, stock instead of production)
 *       or will never get there (the order cancelled, the rest of the batch closed).</li>
 * </ul>
 * The reason a batch is stuck - the order's hold, else its oldest open delay alert, else a failed delivery - is put on
 * the first step that waits.</p>
 */
public final class OrderProgressSteps {

    /** The steps in the order the business names them. */
    public enum Key {
        CONTRACT, PAYMENT, PRODUCTION, RECEIVING, PICKING, CARTON_CHECK, VEHICLE, DEPARTED, IN_TRANSIT, DELIVERED
    }

    public enum State { DONE, CURRENT, TODO, SKIPPED }

    /** Who a waiting step waits for: a role, and the person when one is named (by id, or by name for a driver). */
    public enum Role { SALES, CUSTOMER, PRODUCTION_COORDINATOR, PRODUCER, WAREHOUSE, DRIVER }

    public record Holder(Role role, UUID userId, String name) {

        static Holder of(Role role) {
            return new Holder(role, null, null);
        }
    }

    public record Step(Key key, State state, Instant at, LocalDate expectedAt, Holder holder, String stuckReason) {

        Step withState(State newState, Instant newAt) {
            return new Step(key, newState, newAt, newState == State.DONE ? null : expectedAt,
                    newState == State.CURRENT ? holder : null, null);
        }

        Step stuck(String reason) {
            return new Step(key, state, at, expectedAt, holder, reason);
        }
    }

    /**
     * The batch's own pick (not a redelivery's, not a make-up's) and its carton check session.
     *
     * @param status     PENDING, PICKING, STAGED or PICKED
     * @param packStatus the carton check session's: PENDING, IN_PROGRESS or COMPLETED; null while none was opened
     */
    public record Pick(String status, UUID assignee, Instant createdAt, Instant startedAt, Instant pickedAt,
                       Instant stagedAt, String packStatus, UUID packStartedBy, Instant packStartedAt,
                       Instant packedAt) {
    }

    /**
     * A shipment of the batch's pick and the vehicle carrying it.
     *
     * @param loadStatus the vehicle's trip; null while the shipment is on none
     * @param vehicleAt  when the trip was given its vehicle (assigned, or booked on a trip of before)
     * @param onTheWayAt the first milestone of the journey: DEPARTED tapped by the driver, or PICKED_UP / IN_TRANSIT
     * @param arrivedAt  the driver's ARRIVED of this shipment
     */
    public record Leg(UUID shipmentId, String shipmentStatus, Instant handedOverAt, Instant outcomeAt,
                      String loadStatus, Instant vehicleAt, Instant dispatchedAt, UUID driverUserId, String driverName,
                      Instant onTheWayAt, Instant arrivedAt) {

        boolean onAVehicle() {
            return vehicleAt != null && loadStatus != null && !"PLANNED".equals(loadStatus);
        }

        boolean left() {
            return dispatchedAt != null || handedOverAt != null;
        }

        Instant leftAt() {
            return dispatchedAt != null ? dispatchedAt : handedOverAt;
        }

        boolean delivered() {
            return "DELIVERED".equals(shipmentStatus) || "DELIVERED_WITH_EXCEPTIONS".equals(shipmentStatus);
        }

        boolean failed() {
            return "DELIVERY_FAILED".equals(shipmentStatus) || "RETURNED".equals(shipmentStatus);
        }

        boolean reachedAnOutcome() {
            return delivered() || failed();
        }
    }

    private static final Set<String> TERMINAL_ORDER = Set.of("CANCELLED");
    private static final Set<String> PICKED = Set.of("PICKED", "STAGED");
    private static final Set<String> STOCK_COVERED = Set.of("READY", "IN_DELIVERY", "DELIVERED");

    private OrderProgressSteps() {
    }

    /**
     * The ten steps of {@code batch}.
     *
     * @param pick the batch's own pick; null while none was made
     * @param legs the shipments of that pick, cancelled ones left out
     */
    public static List<Step> of(OrderBatchProgress.Progress order, OrderBatchProgress.Batch batch, Pick pick,
                                List<Leg> legs) {
        List<Step> steps = new ArrayList<>();
        steps.add(contract(order.contract()));
        boolean signed = order.contract() != null && order.contract().signedAt() != null;
        steps.add(payment(batch.payment(), signed));
        steps.add(production(batch, signed));
        steps.add(receiving(batch.production(), steps.get(2).state()));
        steps.add(picking(batch, pick));
        steps.add(cartonCheck(pick));
        steps.add(vehicle(pick, legs));
        steps.add(departed(legs));
        steps.add(inTransit(legs));
        steps.add(delivered(batch, legs));
        backFill(steps);
        if (TERMINAL_ORDER.contains(order.orderStatus()) || "CLOSED".equals(batch.state())) {
            steps.replaceAll(s -> s.state() == State.DONE || s.state() == State.SKIPPED ? s
                    : s.withState(State.SKIPPED, null));
            return List.copyOf(steps);
        }
        String reason = stuckReason(order, batch, legs);
        if (reason != null) {
            for (int i = 0; i < steps.size(); i++) {
                if (steps.get(i).state() == State.CURRENT) {
                    steps.set(i, steps.get(i).stuck(reason));
                    break;
                }
            }
        }
        return List.copyOf(steps);
    }

    static Step contract(OrderBatchProgress.Contract contract) {
        if (contract != null && contract.signedAt() != null) {
            return done(Key.CONTRACT, contract.signedAt());
        }
        if (contract != null && contract.sentAt() != null) {
            return new Step(Key.CONTRACT, State.CURRENT, contract.sentAt(), null, Holder.of(Role.CUSTOMER), null);
        }
        return new Step(Key.CONTRACT, State.CURRENT, null, null, Holder.of(Role.SALES), null);
    }

    static Step payment(OrderBatchProgress.Payment payment, boolean signed) {
        if (!signed) {
            // The installments are opened at signing: before it, what is to pay is not known yet.
            return todo(Key.PAYMENT, null);
        }
        if (payment.installments() == 0) {
            return skipped(Key.PAYMENT);
        }
        if (payment.paid() == payment.installments()) {
            return done(Key.PAYMENT, payment.paidInFullAt());
        }
        if (payment.anyDue()) {
            return new Step(Key.PAYMENT, State.CURRENT, null, payment.nextDueDate(), Holder.of(Role.CUSTOMER), null);
        }
        return todo(Key.PAYMENT, payment.nextDueDate());
    }

    static Step production(OrderBatchProgress.Batch batch, boolean signed) {
        OrderBatchProgress.Production made = batch.production();
        if (made.productionOrders() == 0) {
            if (!signed) {
                return todo(Key.PRODUCTION, null);
            }
            boolean covered = batch.releasedAt() != null || batch.deliveredAt() != null
                    || batch.heldCartons() >= batch.cartons() || STOCK_COVERED.contains(batch.state());
            return covered ? skipped(Key.PRODUCTION)
                    : new Step(Key.PRODUCTION, State.CURRENT, null, null, Holder.of(Role.PRODUCTION_COORDINATOR),
                    null);
        }
        if (made.firstReceiptAt() != null || made.receivedCartons() > 0 || made.receivedInFullAt() != null) {
            return done(Key.PRODUCTION, made.firstReceiptAt() != null ? made.firstReceiptAt()
                    : made.receivedInFullAt());
        }
        if (made.drafts() == made.productionOrders() || made.sentAt() == null) {
            return new Step(Key.PRODUCTION, State.CURRENT, null, made.needByDate(),
                    Holder.of(Role.PRODUCTION_COORDINATOR), null);
        }
        return new Step(Key.PRODUCTION, State.CURRENT, made.sentAt(),
                made.expectedCompletionDate() != null ? made.expectedCompletionDate() : made.needByDate(),
                Holder.of(Role.PRODUCER), null);
    }

    static Step receiving(OrderBatchProgress.Production made, State production) {
        if (production == State.SKIPPED) {
            return skipped(Key.RECEIVING);
        }
        if (made.productionOrders() > 0 && made.receivedInFullAt() != null) {
            return done(Key.RECEIVING, made.receivedInFullAt());
        }
        if (production == State.DONE) {
            return new Step(Key.RECEIVING, State.CURRENT, made.firstReceiptAt(), null, Holder.of(Role.WAREHOUSE),
                    null);
        }
        return todo(Key.RECEIVING, made.productionOrders() == 0 ? null
                : made.expectedCompletionDate() != null ? made.expectedCompletionDate() : made.needByDate());
    }

    static Step picking(OrderBatchProgress.Batch batch, Pick pick) {
        if (pick != null && PICKED.contains(pick.status())) {
            return done(Key.PICKING, pick.pickedAt() != null ? pick.pickedAt() : pick.stagedAt());
        }
        if (pick != null) {
            return new Step(Key.PICKING, State.CURRENT, pick.startedAt() != null ? pick.startedAt()
                    : pick.createdAt(), null, new Holder(Role.WAREHOUSE, pick.assignee(), null), null);
        }
        if (batch.releasedAt() != null) {
            // Released, and the warehouse has not made its pick task yet.
            return new Step(Key.PICKING, State.CURRENT, batch.releasedAt(), null, Holder.of(Role.WAREHOUSE), null);
        }
        return todo(Key.PICKING, null);
    }

    static Step cartonCheck(Pick pick) {
        if (pick == null || !PICKED.contains(pick.status())) {
            return todo(Key.CARTON_CHECK, null);
        }
        if ("COMPLETED".equals(pick.packStatus())) {
            return done(Key.CARTON_CHECK, pick.packedAt());
        }
        if (pick.packStatus() != null) {
            return new Step(Key.CARTON_CHECK, State.CURRENT, pick.packStartedAt(), null,
                    new Holder(Role.WAREHOUSE, pick.packStartedBy(), null), null);
        }
        return new Step(Key.CARTON_CHECK, State.CURRENT, pick.pickedAt() != null ? pick.pickedAt()
                : pick.stagedAt(), null, Holder.of(Role.WAREHOUSE), null);
    }

    static Step vehicle(Pick pick, List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(l -> l.onAVehicle() || l.left())) {
            return done(Key.VEHICLE, latest(legs, l -> l.vehicleAt() != null ? l.vehicleAt() : l.leftAt()));
        }
        if (!legs.isEmpty() || pick != null && "COMPLETED".equals(pick.packStatus())) {
            return new Step(Key.VEHICLE, State.CURRENT, pick == null ? null : pick.packedAt(), null,
                    Holder.of(Role.WAREHOUSE), null);
        }
        return todo(Key.VEHICLE, null);
    }

    static Step departed(List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(Leg::left)) {
            return done(Key.DEPARTED, latest(legs, Leg::leftAt));
        }
        return legs.stream().filter(l -> !l.left() && l.onAVehicle()).findFirst()
                .map(l -> new Step(Key.DEPARTED, State.CURRENT, l.vehicleAt(), null, l.driverUserId() == null
                        && l.driverName() == null ? Holder.of(Role.WAREHOUSE)
                        : new Holder(Role.DRIVER, l.driverUserId(), l.driverName()), null))
                .orElseGet(() -> todo(Key.DEPARTED, null));
    }

    static Step inTransit(List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(l -> l.onTheWayAt() != null)) {
            return done(Key.IN_TRANSIT, latest(legs, Leg::onTheWayAt));
        }
        if (!legs.isEmpty() && legs.stream().allMatch(l -> l.onTheWayAt() != null || l.reachedAnOutcome())) {
            // Delivered (or not) without a milestone - a trip of before: it was on its way from when it left.
            return done(Key.IN_TRANSIT, latest(legs, l -> l.onTheWayAt() != null ? l.onTheWayAt() : l.leftAt()));
        }
        return legs.stream().filter(l -> l.left() && l.onTheWayAt() == null && !l.reachedAnOutcome()).findFirst()
                .map(l -> new Step(Key.IN_TRANSIT, State.CURRENT, l.leftAt(), null,
                        new Holder(Role.DRIVER, l.driverUserId(), l.driverName()), null))
                .orElseGet(() -> todo(Key.IN_TRANSIT, null));
    }

    static Step delivered(OrderBatchProgress.Batch batch, List<Leg> legs) {
        if (batch.deliveredAt() != null) {
            return done(Key.DELIVERED, batch.deliveredAt());
        }
        if (batch.state() == null && !legs.isEmpty() && legs.stream().allMatch(Leg::delivered)) {
            // No schedule to say "in full" (an order of before): its shipments are the answer.
            return done(Key.DELIVERED, latest(legs, l -> l.outcomeAt() != null ? l.outcomeAt() : l.arrivedAt()));
        }
        if (!legs.isEmpty() && legs.stream().allMatch(Leg::delivered)) {
            // Its shipments arrived, the batch is not delivered in full: a shortfall waits for Sales' choice, or the
            // rest of a partial shipment for the warehouse.
            boolean shortfall = legs.stream().anyMatch(l -> "DELIVERED_WITH_EXCEPTIONS".equals(l.shipmentStatus()));
            return new Step(Key.DELIVERED, State.CURRENT, latest(legs, Leg::outcomeAt), batch.windowEnd(),
                    Holder.of(shortfall ? Role.SALES : Role.WAREHOUSE), null);
        }
        if (legs.stream().anyMatch(Leg::failed)) {
            return new Step(Key.DELIVERED, State.CURRENT, legs.stream().filter(Leg::failed).map(Leg::outcomeAt)
                    .filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null), batch.windowEnd(),
                    Holder.of(Role.SALES), null);
        }
        return legs.stream().filter(Leg::left).findFirst()
                .map(l -> new Step(Key.DELIVERED, State.CURRENT, l.leftAt(), batch.windowEnd(),
                        new Holder(Role.DRIVER, l.driverUserId(), l.driverName()), null))
                .orElseGet(() -> todo(Key.DELIVERED, batch.windowEnd()));
    }

    /** A warehouse step a later one has passed is passed too, with no moment when its own fact is missing. */
    private static void backFill(List<Step> steps) {
        int from = Key.PICKING.ordinal();
        boolean laterDone = false;
        for (int i = steps.size() - 1; i >= from; i--) {
            Step step = steps.get(i);
            if (step.state() == State.DONE) {
                laterDone = true;
            } else if (laterDone && step.state() != State.SKIPPED) {
                steps.set(i, step.withState(State.DONE, null));
            }
        }
    }

    /** Why the batch is stuck: the order's hold, else its oldest open delay alert, else a failed delivery. */
    private static String stuckReason(OrderBatchProgress.Progress order, OrderBatchProgress.Batch batch,
                                      List<Leg> legs) {
        if (order.holdReason() != null) {
            return "HOLD_" + order.holdReason();
        }
        if (!batch.openAlerts().isEmpty()) {
            return batch.openAlerts().get(0);
        }
        return legs.stream().anyMatch(Leg::failed) ? "DELIVERY_FAILED" : null;
    }

    private static Instant latest(List<Leg> legs, Function<Leg, Instant> moment) {
        return legs.stream().map(moment).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }

    private static Step done(Key key, Instant at) {
        return new Step(key, State.DONE, at, null, null, null);
    }

    private static Step todo(Key key, LocalDate expectedAt) {
        return new Step(key, State.TODO, null, expectedAt, null, null);
    }

    private static Step skipped(Key key) {
        return new Step(key, State.SKIPPED, null, null, null, null);
    }
}
