package com.stockflow.fulfillment.internal.domain;

import com.stockflow.order.api.OrderBatchProgress;
import com.stockflow.order.api.OrderBatchProgress.FollowUp;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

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
 *   <li>{@code CURRENT} while it waits, {@code at} since when when that is known, with its holder - the one who can move
 *       it now, never one who is refused (a view naming the wrong holder is worse than none, LUONG-NGHIEP-VU §7.2);</li>
 *   <li>{@code TODO} before that, and while it cannot be known yet whether it is needed (production before the stock
 *       is held);</li>
 *   <li>{@code SKIPPED} when the batch does not need it (nothing to pay before delivery, stock instead of production)
 *       or will never get there (the order cancelled, the rest of the batch closed).</li>
 * </ul>
 *
 * <p>The order's hold stops what the hold stops - drawing up and sending production orders, releasing, picking,
 * checking, handing over - so the first such step of a batch whose goods have not left waits for whoever lifts the
 * hold (accounting a credit hold, the warehouse a shortage, Sales the rest); a producer making goods and the warehouse
 * receiving them carry on. At most one reason per batch: the hold, else the reason of the step itself (no shipping
 * warehouse chosen, a production order closed short, a failed or short delivery waiting for Sales), else the oldest
 * open delay alert - on the step it is about.</p>
 */
public final class OrderProgressSteps {

    /** The steps in the order the business names them. */
    public enum Key {
        CONTRACT, PAYMENT, PRODUCTION, RECEIVING, PICKING, CARTON_CHECK, VEHICLE, DEPARTED, IN_TRANSIT, DELIVERED
    }

    public enum State { DONE, CURRENT, TODO, SKIPPED }

    /**
     * Who a waiting step waits for: the party - a team of the shop, the customer or the producer - and the person when
     * one is named (by id, or by name for a driver). A label of who can move the step, shown to Sales and (as "your
     * turn") to the customer; it grants nothing and is never compared with the caller's roles.
     */
    public enum Party {
        SALES, SALES_MANAGER, ACCOUNTANT, CUSTOMER, PRODUCTION_COORDINATOR, PRODUCER, WAREHOUSE, DRIVER
    }

    /** The customer's five stages, the ten steps grouped (LUONG-NGHIEP-VU §7.2: "khách thấy bản rút gọn"). */
    public enum Stage {
        CONTRACT(Key.CONTRACT),
        PAYMENT(Key.PAYMENT),
        PREPARING(Key.PRODUCTION, Key.RECEIVING, Key.PICKING, Key.CARTON_CHECK, Key.VEHICLE),
        SHIPPING(Key.DEPARTED, Key.IN_TRANSIT),
        DELIVERED(Key.DELIVERED);

        private final List<Key> keys;

        Stage(Key... keys) {
            this.keys = List.of(keys);
        }

        public List<Key> keys() {
            return keys;
        }
    }

    /** Reasons a step gives of itself. */
    public static final String SHIPPING_WAREHOUSE_NOT_CHOSEN = "SHIPPING_WAREHOUSE_NOT_CHOSEN";
    public static final String PRODUCTION_CLOSED_SHORT = "PRODUCTION_CLOSED_SHORT";
    public static final String DELIVERY_FAILED = "DELIVERY_FAILED";
    public static final String DELIVERY_SHORTFALL = "DELIVERY_SHORTFALL";

    public record Holder(Party party, UUID userId, String name) {

        static Holder of(Party party) {
            return new Holder(party, null, null);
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
     * A stage as the customer reads it: no holder, no reason - only whether it waits for them.
     *
     * @param yourTurn the stage waits for the customer (a contract to sign, money to pay, a day to name)
     */
    public record CustomerStage(Stage stage, State state, Instant at, LocalDate expectedAt, boolean yourTurn) {
    }

    /**
     * A pick of the batch and its carton check session.
     *
     * @param status     PENDING, PICKING, STAGED or PICKED
     * @param packStatus the carton check session's: PENDING, IN_PROGRESS or COMPLETED; null while none was opened
     * @param followUp   a redelivery's or a make-up's pick, not the batch's own
     */
    public record Pick(String status, UUID assignee, Instant createdAt, Instant startedAt, Instant pickedAt,
                       Instant stagedAt, String packStatus, UUID packStartedBy, Instant packStartedAt,
                       Instant packedAt, boolean followUp) {

        boolean picked() {
            return PICKED.contains(status);
        }
    }

    /**
     * A shipment of a pick of the batch and the vehicle carrying it.
     *
     * @param loadStatus the vehicle's trip; null while the shipment is on none
     * @param vehicleAt  when the trip was given its vehicle (assigned, or booked on a trip of before)
     * @param onTheWayAt the first milestone of the journey: DEPARTED tapped by the driver, or PICKED_UP / IN_TRANSIT
     * @param arrivedAt  the driver's ARRIVED of this shipment
     * @param followUp   a shipment of a redelivery's or a make-up's pick
     */
    public record Leg(UUID shipmentId, String shipmentStatus, Instant handedOverAt, Instant outcomeAt,
                      String loadStatus, Instant vehicleAt, Instant dispatchedAt, UUID driverUserId, String driverName,
                      Instant onTheWayAt, Instant arrivedAt, boolean followUp) {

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

        boolean enRoute() {
            return left() && !reachedAnOutcome();
        }

        boolean passedInTransit() {
            return onTheWayAt != null || reachedAnOutcome();
        }

        /** Its driver once the trip has one, else the warehouse that has still to give it one. */
        Holder holder() {
            return driverUserId == null && driverName == null ? Holder.of(Party.WAREHOUSE)
                    : new Holder(Party.DRIVER, driverUserId, driverName);
        }
    }

    private static final String CANCELLED = "CANCELLED";
    private static final String CLOSED = "CLOSED";
    private static final Set<String> PICKED = Set.of("PICKED", "STAGED");
    private static final Set<String> STOCK_COVERED = Set.of("READY", "IN_DELIVERY", "DELIVERED");
    private static final Set<String> PRODUCTION_ALERTS = Set.of("AT_RISK", "PRODUCTION_LATE", "PO_NEEDED");
    /** The steps an order's hold stops, in the order they come. */
    private static final List<Key> HELD = List.of(Key.PRODUCTION, Key.RECEIVING, Key.PICKING, Key.CARTON_CHECK,
            Key.VEHICLE, Key.DEPARTED);

    private OrderProgressSteps() {
    }

    /**
     * The ten steps of {@code batch}.
     *
     * @param picks the batch's picks not cancelled, oldest first: its own, and those of its redeliveries and make-ups
     * @param legs  the shipments of those picks, cancelled ones left out
     */
    public static List<Step> of(OrderBatchProgress.Progress order, OrderBatchProgress.Batch batch, List<Pick> picks,
                                List<Leg> legs) {
        Pick own = picks.stream().filter(p -> !p.followUp()).reduce((first, second) -> second).orElse(null);
        List<Pick> followPicks = picks.stream().filter(Pick::followUp).toList();
        List<Leg> ownLegs = legs.stream().filter(l -> !l.followUp()).toList();
        List<Leg> followLegs = legs.stream().filter(Leg::followUp).toList();
        boolean signed = order.contract() != null && order.contract().signedAt() != null;

        List<Step> steps = new ArrayList<>();
        steps.add(contract(order.contract()));
        steps.add(payment(batch.payment(), signed));
        steps.add(production(order, batch, signed));
        steps.add(receiving(batch, steps.get(Key.PRODUCTION.ordinal()).state()));
        steps.add(picking(batch, own));
        steps.add(cartonCheck(own));
        steps.add(vehicle(own, ownLegs));
        steps.add(departed(ownLegs));
        steps.add(inTransit(ownLegs));
        steps.add(delivered(batch, ownLegs, batch.followUps(), followPicks, followLegs));
        backFill(steps);
        if (CANCELLED.equals(order.orderStatus()) || CLOSED.equals(batch.state())) {
            steps.replaceAll(s -> s.state() == State.DONE || s.state() == State.SKIPPED ? s
                    : s.withState(State.SKIPPED, null));
            return List.copyOf(steps);
        }
        reasons(steps, order, batch);
        return List.copyOf(steps);
    }

    /** The customer's five stages of the ten steps: none of the shop's parties, people or reasons. */
    public static List<CustomerStage> forCustomer(List<Step> steps) {
        return Stream.of(Stage.values()).map(stage -> stage(stage, stage.keys().stream()
                .map(k -> steps.get(k.ordinal())).toList())).toList();
    }

    private static CustomerStage stage(Stage stage, List<Step> members) {
        LocalDate expected = members.stream().filter(s -> s.state() != State.DONE && s.state() != State.SKIPPED)
                .map(Step::expectedAt).filter(Objects::nonNull).findFirst().orElse(null);
        Instant lastDone = members.stream().filter(s -> s.state() == State.DONE).map(Step::at).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        if (members.stream().allMatch(s -> s.state() == State.SKIPPED)) {
            return new CustomerStage(stage, State.SKIPPED, null, null, false);
        }
        if (members.stream().allMatch(s -> s.state() == State.DONE || s.state() == State.SKIPPED)) {
            return new CustomerStage(stage, State.DONE, lastDone, null, false);
        }
        Optional<Step> current = members.stream().filter(s -> s.state() == State.CURRENT).findFirst();
        boolean begun = current.isPresent() || members.stream().anyMatch(s -> s.state() == State.DONE);
        if (!begun) {
            return new CustomerStage(stage, State.TODO, null, expected, false);
        }
        boolean yours = members.stream().anyMatch(s -> s.state() == State.CURRENT && s.holder() != null
                && s.holder().party() == Party.CUSTOMER);
        Instant since = current.map(Step::at).filter(Objects::nonNull).orElse(lastDone);
        return new CustomerStage(stage, State.CURRENT, since, expected, yours);
    }

    static Step contract(OrderBatchProgress.Contract contract) {
        if (contract == null) {
            return current(Key.CONTRACT, null, null, Holder.of(Party.SALES));
        }
        if (contract.signedAt() != null) {
            return done(Key.CONTRACT, contract.signedAt());
        }
        if ("CUSTOMER_SIGNED".equals(contract.status())) {
            // The customer signed on the portal; the company's signer signs next (sales-contract-signatures:APPROVE).
            return current(Key.CONTRACT, contract.customerSignedAt(), null, Holder.of(Party.SALES_MANAGER));
        }
        if (contract.sentAt() != null) {
            return current(Key.CONTRACT, contract.sentAt(), null, Holder.of(Party.CUSTOMER));
        }
        if (contract.creditReviewSince() != null) {
            // 15 BR-11: the draft is locked until accounting approves the credit its plan asks for.
            return current(Key.CONTRACT, contract.creditReviewSince(), null, Holder.of(Party.ACCOUNTANT));
        }
        if (contract.termsReviewSince() != null) {
            return current(Key.CONTRACT, contract.termsReviewSince(), null, Holder.of(Party.SALES_MANAGER));
        }
        return current(Key.CONTRACT, null, null, Holder.of(Party.SALES));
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
            return current(Key.PAYMENT, null, payment.nextDueDate(), Holder.of(Party.CUSTOMER));
        }
        return todo(Key.PAYMENT, payment.nextDueDate());
    }

    /**
     * Production (SOAT-CODE-4 #1-#3). With no production order, it is needed only once the stock held at the shipping
     * warehouse falls short - nothing is held before the coordinator chooses the warehouse, nor while the order waits
     * for its money on signing - and only an order the coordinator may draw one up for is the coordinator's. With
     * several, it is done only when none is a draft or still at its producer; one closed short with nothing to replace
     * it is the coordinator's again.
     */
    static Step production(OrderBatchProgress.Progress order, OrderBatchProgress.Batch batch, boolean signed) {
        OrderBatchProgress.Production made = batch.production();
        if (made.productionOrders() == 0) {
            if (!signed) {
                return todo(Key.PRODUCTION, null);
            }
            if (covered(batch)) {
                return skipped(Key.PRODUCTION);
            }
            if (!order.productionAllowed()) {
                // Waiting for its payment on signing, on hold, or past production: whether it is needed is not known
                // yet, or not the coordinator's to act on now.
                return todo(Key.PRODUCTION, null);
            }
            if (!order.shippingWarehouseChosen()) {
                // Nothing is held before the coordinator chooses where it ships from (since 18/12 nobody else may);
                // a production order is refused until then.
                return current(Key.PRODUCTION, null, null, Holder.of(Party.PRODUCTION_COORDINATOR))
                        .stuck(SHIPPING_WAREHOUSE_NOT_CHOSEN);
            }
            return current(Key.PRODUCTION, null, null, Holder.of(Party.PRODUCTION_COORDINATOR));
        }
        if (closedShortUncovered(batch)) {
            return current(Key.PRODUCTION, made.receivedInFullAt(), null, Holder.of(Party.PRODUCTION_COORDINATOR))
                    .stuck(PRODUCTION_CLOSED_SHORT);
        }
        if (made.drafts() > 0) {
            return current(Key.PRODUCTION, null, made.needByDate(), Holder.of(Party.PRODUCTION_COORDINATOR));
        }
        if (made.atProducer() > 0) {
            return current(Key.PRODUCTION, made.sentAt(), made.expectedCompletionDate() != null
                    ? made.expectedCompletionDate() : made.needByDate(), Holder.of(Party.PRODUCER));
        }
        return done(Key.PRODUCTION, made.arrivedAt());
    }

    static Step receiving(OrderBatchProgress.Batch batch, State production) {
        OrderBatchProgress.Production made = batch.production();
        if (production == State.SKIPPED) {
            return skipped(Key.RECEIVING);
        }
        if (made.productionOrders() > 0 && made.finished() == made.productionOrders() && !closedShortUncovered(batch)) {
            return done(Key.RECEIVING, made.receivedInFullAt());
        }
        if (made.atDock() > 0) {
            return current(Key.RECEIVING, made.dockSince(), null, Holder.of(Party.WAREHOUSE));
        }
        return todo(Key.RECEIVING, made.productionOrders() == 0 || closedShortUncovered(batch) ? null
                : made.expectedCompletionDate() != null ? made.expectedCompletionDate() : made.needByDate());
    }

    static Step picking(OrderBatchProgress.Batch batch, Pick pick) {
        if (pick != null && pick.picked()) {
            return done(Key.PICKING, pick.pickedAt() != null ? pick.pickedAt() : pick.stagedAt());
        }
        if (pick != null) {
            return current(Key.PICKING, pick.startedAt() != null ? pick.startedAt() : pick.createdAt(), null,
                    new Holder(Party.WAREHOUSE, pick.assignee(), null));
        }
        if (batch.releasedAt() != null) {
            // Released, and the warehouse has not made its pick task yet.
            return current(Key.PICKING, batch.releasedAt(), null, Holder.of(Party.WAREHOUSE));
        }
        return todo(Key.PICKING, null);
    }

    static Step cartonCheck(Pick pick) {
        if (pick == null || !pick.picked()) {
            return todo(Key.CARTON_CHECK, null);
        }
        if ("COMPLETED".equals(pick.packStatus())) {
            return done(Key.CARTON_CHECK, pick.packedAt());
        }
        if (pick.packStatus() != null) {
            return current(Key.CARTON_CHECK, pick.packStartedAt(), null,
                    new Holder(Party.WAREHOUSE, pick.packStartedBy(), null));
        }
        return current(Key.CARTON_CHECK, pick.pickedAt() != null ? pick.pickedAt() : pick.stagedAt(), null,
                Holder.of(Party.WAREHOUSE));
    }

    static Step vehicle(Pick pick, List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(l -> l.onAVehicle() || l.left())) {
            return done(Key.VEHICLE, latest(legs, l -> l.vehicleAt() != null ? l.vehicleAt() : l.leftAt()));
        }
        if (!legs.isEmpty() || pick != null && "COMPLETED".equals(pick.packStatus())) {
            return current(Key.VEHICLE, pick == null ? null : pick.packedAt(), null, Holder.of(Party.WAREHOUSE));
        }
        return todo(Key.VEHICLE, null);
    }

    static Step departed(List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(Leg::left)) {
            return done(Key.DEPARTED, latest(legs, Leg::leftAt));
        }
        Optional<Leg> boarded = legs.stream().filter(l -> !l.left() && l.onAVehicle()).findFirst();
        if (boarded.isPresent()) {
            return current(Key.DEPARTED, boarded.get().vehicleAt(), null, boarded.get().holder());
        }
        if (legs.stream().anyMatch(Leg::left)) {
            // Part of it left; the rest has no vehicle yet.
            return current(Key.DEPARTED, latest(legs, Leg::leftAt), null, Holder.of(Party.WAREHOUSE));
        }
        return todo(Key.DEPARTED, null);
    }

    /**
     * On its way. A batch on two vehicles at different stages (SOAT-CODE-4 #6): once one has passed this step and
     * another has not, it waits for the one that has not - its driver on the way, or the one still to leave.
     */
    static Step inTransit(List<Leg> legs) {
        if (!legs.isEmpty() && legs.stream().allMatch(l -> l.onTheWayAt() != null)) {
            return done(Key.IN_TRANSIT, latest(legs, Leg::onTheWayAt));
        }
        if (!legs.isEmpty() && legs.stream().allMatch(Leg::passedInTransit)) {
            // Delivered (or not) without a milestone - a trip of before: it was on its way from when it left.
            return done(Key.IN_TRANSIT, latest(legs, l -> l.onTheWayAt() != null ? l.onTheWayAt() : l.leftAt()));
        }
        Optional<Leg> going = legs.stream().filter(l -> l.left() && !l.passedInTransit()).findFirst();
        if (going.isPresent()) {
            return current(Key.IN_TRANSIT, going.get().leftAt(), null, going.get().holder());
        }
        if (legs.stream().anyMatch(Leg::passedInTransit)) {
            Leg waiting = legs.stream().filter(l -> !l.passedInTransit()).findFirst().orElseThrow();
            return current(Key.IN_TRANSIT, latest(legs, l -> l.onTheWayAt() != null ? l.onTheWayAt() : l.leftAt()),
                    null, waiting.holder());
        }
        return todo(Key.IN_TRANSIT, null);
    }

    /**
     * Delivered: the batch delivered in full (received, reduced or made up). Until then it waits, in this order, for
     * <ol>
     *   <li>a decision after a failed or short delivery - Sales', or the customer's day for goods kept for them;</li>
     *   <li>a driver on the way with goods of it, its own or carried again;</li>
     *   <li>a redelivery or make-up being carried out (SOAT-CODE-4 #5): the warehouse receiving the goods back,
     *       releasing, picking and checking them, giving them a vehicle - then its driver;</li>
     *   <li>the rest of the batch still to leave, once part of it arrived;</li>
     * </ol>
     * and an order of before the follow-ups (a failure with no case) waits for Sales as it always did.
     */
    static Step delivered(OrderBatchProgress.Batch batch, List<Leg> own, List<FollowUp> followUps,
                          List<Pick> followPicks, List<Leg> followLegs) {
        if (batch.deliveredAt() != null) {
            return done(Key.DELIVERED, batch.deliveredAt());
        }
        List<Leg> all = Stream.concat(own.stream(), followLegs.stream()).toList();
        if (CLOSED.equals(batch.state())) {
            // SOAT-CODE-4 #7: part of it arrived before the rest was closed - that part was delivered.
            return all.stream().anyMatch(Leg::delivered) ? done(Key.DELIVERED, latest(all.stream()
                    .filter(Leg::delivered).toList(), Leg::outcomeAt)) : todo(Key.DELIVERED, null);
        }
        if (batch.state() == null && followUps.isEmpty() && !own.isEmpty() && own.stream().allMatch(Leg::delivered)) {
            // No schedule to say "in full" (an order of before): its shipments are the answer.
            return done(Key.DELIVERED, latest(own, l -> l.outcomeAt() != null ? l.outcomeAt() : l.arrivedAt()));
        }
        Optional<FollowUp> decision = first(followUps, "AWAITING_SALES").or(() -> first(followUps,
                "AWAITING_CUSTOMER"));
        if (decision.isPresent()) {
            FollowUp f = decision.get();
            if ("AWAITING_CUSTOMER".equals(f.stage())) {
                return current(Key.DELIVERED, f.since(), batch.windowEnd(), Holder.of(Party.CUSTOMER));
            }
            return current(Key.DELIVERED, f.since(), batch.windowEnd(), Holder.of(Party.SALES))
                    .stuck("SHORTFALL_CARD".equals(f.kind()) ? DELIVERY_SHORTFALL : DELIVERY_FAILED);
        }
        Optional<Leg> enRoute = all.stream().filter(Leg::enRoute).findFirst();
        if (enRoute.isPresent()) {
            return current(Key.DELIVERED, enRoute.get().leftAt(), batch.windowEnd(), enRoute.get().holder());
        }
        Optional<FollowUp> work = first(followUps, "AWAITING_GOODS_BACK").or(() -> first(followUps,
                "AWAITING_RELEASE")).or(() -> first(followUps, "RELEASED"));
        if (work.isPresent()) {
            Holder holder = "RELEASED".equals(work.get().stage()) ? carryingAgain(followPicks, followLegs)
                    : Holder.of(Party.WAREHOUSE);
            return current(Key.DELIVERED, work.get().since(), batch.windowEnd(), holder);
        }
        Optional<Leg> behind = own.stream().filter(l -> !l.left()).findFirst();
        if (behind.isPresent() && all.stream().anyMatch(Leg::reachedAnOutcome)) {
            return current(Key.DELIVERED, latest(all, Leg::outcomeAt), batch.windowEnd(), behind.get().holder());
        }
        if (!own.isEmpty() && own.stream().allMatch(Leg::reachedAnOutcome)) {
            if (all.stream().anyMatch(Leg::failed)) {
                return current(Key.DELIVERED, earliest(all.stream().filter(Leg::failed).toList(), Leg::outcomeAt),
                        batch.windowEnd(), Holder.of(Party.SALES)).stuck(DELIVERY_FAILED);
            }
            // Its shipments arrived and the batch is not delivered in full: the rest of it is still to ship.
            return current(Key.DELIVERED, latest(all, Leg::outcomeAt), batch.windowEnd(), Holder.of(Party.WAREHOUSE));
        }
        return todo(Key.DELIVERED, batch.windowEnd());
    }

    /** Who carries released goods again now: their picker, their checker, the vehicle's driver, else the warehouse. */
    private static Holder carryingAgain(List<Pick> picks, List<Leg> legs) {
        Optional<Pick> picking = picks.stream().filter(p -> !p.picked()).findFirst();
        if (picking.isPresent()) {
            return new Holder(Party.WAREHOUSE, picking.get().assignee(), null);
        }
        Optional<Pick> checking = picks.stream().filter(p -> !"COMPLETED".equals(p.packStatus())).findFirst();
        if (checking.isPresent()) {
            return new Holder(Party.WAREHOUSE, checking.get().packStartedBy(), null);
        }
        return legs.stream().filter(l -> !l.left()).findFirst().map(Leg::holder).orElse(Holder.of(Party.WAREHOUSE));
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

    /** One reason per batch: the hold, else a step's own, else the oldest open delay alert on the step it is about. */
    private static void reasons(List<Step> steps, OrderBatchProgress.Progress order, OrderBatchProgress.Batch batch) {
        if (order.holdReason() != null) {
            clearReasons(steps);
            hold(steps, order);
            return;
        }
        if (steps.stream().anyMatch(s -> s.stuckReason() != null) || batch.openAlerts().isEmpty()) {
            return;
        }
        String alert = batch.openAlerts().get(0);
        Step production = steps.get(Key.PRODUCTION.ordinal());
        if (PRODUCTION_ALERTS.contains(alert) && production.state() == State.CURRENT) {
            steps.set(Key.PRODUCTION.ordinal(), production.stuck(alert));
            return;
        }
        firstCurrent(steps).ifPresent(i -> steps.set(i, steps.get(i).stuck(alert)));
    }

    /**
     * The order's hold, on the first step of the batch it stops, which then waits for whoever lifts it (SOAT-CODE-4 #4):
     * accounting for a credit hold, the warehouse for a shortage (it reallocates), Sales for the rest. A producer
     * making goods, or the warehouse receiving them, is not stopped: the hold is then said on the first waiting step
     * without taking it from its holder. A batch whose goods have all left is not stopped at all.
     */
    private static void hold(List<Step> steps, OrderBatchProgress.Progress order) {
        String reason = "HOLD_" + order.holdReason();
        Party lifter = switch (order.holdReason()) {
            case "CREDIT" -> Party.ACCOUNTANT;
            case "INVENTORY" -> Party.WAREHOUSE;
            default -> Party.SALES;
        };
        for (Key key : HELD) {
            Step step = steps.get(key.ordinal());
            if (step.state() == State.DONE || step.state() == State.SKIPPED) {
                continue;
            }
            boolean goingOn = key == Key.RECEIVING || key == Key.PRODUCTION && step.holder() != null
                    && step.holder().party() == Party.PRODUCER;
            if (goingOn) {
                firstCurrent(steps).ifPresent(i -> steps.set(i, steps.get(i).stuck(reason)));
                return;
            }
            Holder holder = step.holder() != null && step.holder().party() == lifter ? step.holder()
                    : Holder.of(lifter);
            steps.set(key.ordinal(), new Step(key, State.CURRENT, order.holdSince(), step.expectedAt(), holder,
                    reason));
            return;
        }
    }

    private static void clearReasons(List<Step> steps) {
        steps.replaceAll(s -> s.stuckReason() == null ? s : s.stuck(null));
    }

    private static Optional<Integer> firstCurrent(List<Step> steps) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).state() == State.CURRENT) {
                return Optional.of(i);
            }
        }
        return Optional.empty();
    }

    /** Covered by stock: released, delivered, every carton held, or a schedule state that says so. */
    private static boolean covered(OrderBatchProgress.Batch batch) {
        return batch.releasedAt() != null || batch.deliveredAt() != null || batch.heldCartons() >= batch.cartons()
                || STOCK_COVERED.contains(batch.state());
    }

    /** Every production order finished, one of them closed short, and the stock still short: another is needed. */
    private static boolean closedShortUncovered(OrderBatchProgress.Batch batch) {
        OrderBatchProgress.Production made = batch.production();
        return made.productionOrders() > 0 && made.finished() == made.productionOrders() && made.closedShort() > 0
                && !covered(batch);
    }

    private static Optional<FollowUp> first(List<FollowUp> followUps, String stage) {
        Predicate<FollowUp> at = f -> stage.equals(f.stage());
        return followUps.stream().filter(at).min(Comparator.comparing(FollowUp::since,
                Comparator.nullsLast(Comparator.naturalOrder())));
    }

    private static Instant latest(List<Leg> legs, Function<Leg, Instant> moment) {
        return legs.stream().map(moment).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }

    private static Instant earliest(List<Leg> legs, Function<Leg, Instant> moment) {
        return legs.stream().map(moment).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
    }

    private static Step current(Key key, Instant since, LocalDate expectedAt, Holder holder) {
        return new Step(key, State.CURRENT, since, expectedAt, holder, null);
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
