package com.stockflow.fulfillment.internal.domain;

import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Key;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Leg;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Pick;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Role;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.State;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Step;
import com.stockflow.order.api.OrderBatchProgress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The ten steps of a delivery batch, judged from the facts (quote rework plan §8.2; LUONG-NGHIEP-VU §7.2). */
class OrderProgressStepsTest {

    private static final Instant T0 = Instant.parse("2026-12-01T02:00:00Z");
    private static final UUID BATCH = UUID.randomUUID();
    private static final UUID PICKER = UUID.randomUUID();
    private static final UUID DRIVER = UUID.randomUUID();
    private static final LocalDate WINDOW_END = LocalDate.parse("2026-12-20");

    private static Instant at(int hours) {
        return T0.plusSeconds(hours * 3600L);
    }

    private static OrderBatchProgress.Contract signed() {
        return new OrderBatchProgress.Contract("HD-1", "SIGNED", at(0), at(1));
    }

    private static OrderBatchProgress.Payment paid() {
        return new OrderBatchProgress.Payment(1, 1, false, null, at(2));
    }

    private static OrderBatchProgress.Production none() {
        return new OrderBatchProgress.Production(0, 0, null, null, null, null, 0, 0, null, null);
    }

    private static OrderBatchProgress.Production received() {
        return new OrderBatchProgress.Production(1, 0, "PO-1", at(3), LocalDate.parse("2026-12-10"), null, 40, 40,
                at(10), at(11));
    }

    private static OrderBatchProgress.Batch batch(String state, int held, Instant released, Instant delivered,
                                                  OrderBatchProgress.Payment payment,
                                                  OrderBatchProgress.Production production, List<String> alerts) {
        return new OrderBatchProgress.Batch(BATCH, 1, LocalDate.parse("2026-12-15"), WINDOW_END, state, false, 40,
                held, released, delivered, payment, production, alerts);
    }

    private static OrderBatchProgress.Progress order(String status, String hold, OrderBatchProgress.Contract contract,
                                                     OrderBatchProgress.Batch batch) {
        return new OrderBatchProgress.Progress(UUID.randomUUID(), "SO-1", UUID.randomUUID(), status, hold, contract,
                List.of(batch));
    }

    private static Pick picked(String packStatus, Instant packedAt) {
        return new Pick("PICKED", PICKER, at(20), at(21), at(22), null, packStatus, PICKER,
                packStatus == null ? null : at(23), packedAt);
    }

    private static Leg leg(String shipmentStatus, String loadStatus, Instant vehicleAt, Instant dispatchedAt,
                           Instant onTheWay, Instant outcome) {
        return new Leg(UUID.randomUUID(), shipmentStatus, dispatchedAt, outcome, loadStatus, vehicleAt, dispatchedAt,
                DRIVER, "Tài xế A", onTheWay, null);
    }

    private static Step step(List<Step> steps, Key key) {
        return steps.get(key.ordinal());
    }

    @Test
    @DisplayName("a delivered batch: all ten steps done, each with its moment")
    void aDeliveredBatchIsDoneThroughout() {
        OrderBatchProgress.Batch b = batch("DELIVERED", 40, at(19), at(40), paid(), received(), List.of());
        List<Step> steps = OrderProgressSteps.of(order("DELIVERED", null, signed(), b), b,
                picked("COMPLETED", at(24)), List.of(leg("DELIVERED", "COMPLETED", at(25), at(30), at(31), at(39))));

        assertThat(steps).extracting(Step::key).containsExactly(Key.values());
        assertThat(steps).allSatisfy(s -> {
            assertThat(s.state()).as(s.key().name()).isEqualTo(State.DONE);
            assertThat(s.at()).as(s.key().name()).isNotNull();
            assertThat(s.holder()).isNull();
        });
        assertThat(steps).extracting(Step::at).containsExactly(at(1), at(2), at(10), at(11), at(22), at(24), at(25),
                at(30), at(31), at(40));
    }

    @Test
    @DisplayName("an unsigned contract waits for the customer once sent; payment and production are not known yet")
    void beforeSigning() {
        OrderBatchProgress.Batch b = batch(null, 0, null, null, new OrderBatchProgress.Payment(0, 0, false, null,
                null), none(), List.of());
        List<Step> steps = OrderProgressSteps.of(order("PENDING_CONTRACT", null,
                new OrderBatchProgress.Contract("HD-1", "SENT", at(0), null), b), b, null, List.of());

        assertThat(step(steps, Key.CONTRACT).state()).isEqualTo(State.CURRENT);
        assertThat(step(steps, Key.CONTRACT).holder().role()).isEqualTo(Role.CUSTOMER);
        assertThat(step(steps, Key.CONTRACT).at()).isEqualTo(at(0));
        assertThat(steps.subList(1, 10)).allSatisfy(s -> assertThat(s.state()).isEqualTo(State.TODO));
        assertThat(step(steps, Key.DELIVERED).expectedAt()).isEqualTo(WINDOW_END);
    }

    @Test
    @DisplayName("a draft contract is Sales'")
    void aDraftContractIsSales() {
        assertThat(OrderProgressSteps.contract(new OrderBatchProgress.Contract("HD-1", "DRAFT", null, null)).holder()
                .role()).isEqualTo(Role.SALES);
        assertThat(OrderProgressSteps.contract(null).holder().role()).isEqualTo(Role.SALES);
    }

    @Test
    @DisplayName("payment: nothing due before delivery is skipped; a due one waits for the customer with its day")
    void payment() {
        assertThat(OrderProgressSteps.payment(new OrderBatchProgress.Payment(0, 0, false, null, null), true).state())
                .isEqualTo(State.SKIPPED);
        Step due = OrderProgressSteps.payment(new OrderBatchProgress.Payment(2, 1, true,
                LocalDate.parse("2026-12-05"), null), true);
        assertThat(due.state()).isEqualTo(State.CURRENT);
        assertThat(due.holder().role()).isEqualTo(Role.CUSTOMER);
        assertThat(due.expectedAt()).isEqualTo(LocalDate.parse("2026-12-05"));
        assertThat(OrderProgressSteps.payment(new OrderBatchProgress.Payment(2, 1, false, null, null), true).state())
                .isEqualTo(State.TODO);
        assertThat(OrderProgressSteps.payment(paid(), true).at()).isEqualTo(at(2));
    }

    @Test
    @DisplayName("production: covered by stock is skipped with receiving; short with no production order waits for "
            + "the coordinator; a sent one for the producer by its expected day")
    void production() {
        OrderBatchProgress.Batch covered = batch("READY", 40, null, null, paid(), none(), List.of());
        assertThat(OrderProgressSteps.production(covered, true).state()).isEqualTo(State.SKIPPED);
        assertThat(OrderProgressSteps.receiving(none(), State.SKIPPED).state()).isEqualTo(State.SKIPPED);

        OrderBatchProgress.Batch shortOfStock = batch("AWAITING_STOCK", 10, null, null, paid(), none(), List.of());
        Step needed = OrderProgressSteps.production(shortOfStock, true);
        assertThat(needed.state()).isEqualTo(State.CURRENT);
        assertThat(needed.holder().role()).isEqualTo(Role.PRODUCTION_COORDINATOR);

        OrderBatchProgress.Production sent = new OrderBatchProgress.Production(1, 0, "PO-1", at(3),
                LocalDate.parse("2026-12-10"), LocalDate.parse("2026-12-08"), 40, 0, null, null);
        Step making = OrderProgressSteps.production(batch("AWAITING_STOCK", 0, null, null, paid(), sent, List.of()),
                true);
        assertThat(making.state()).isEqualTo(State.CURRENT);
        assertThat(making.holder().role()).isEqualTo(Role.PRODUCER);
        assertThat(making.at()).isEqualTo(at(3));
        assertThat(making.expectedAt()).isEqualTo(LocalDate.parse("2026-12-08"));
        assertThat(OrderProgressSteps.receiving(sent, State.CURRENT).state()).isEqualTo(State.TODO);

        OrderBatchProgress.Production draft = new OrderBatchProgress.Production(1, 1, "PO-1", null,
                LocalDate.parse("2026-12-10"), null, 40, 0, null, null);
        assertThat(OrderProgressSteps.production(batch("AWAITING_STOCK", 0, null, null, paid(), draft, List.of()),
                true).holder().role()).isEqualTo(Role.PRODUCTION_COORDINATOR);

        OrderBatchProgress.Production arriving = new OrderBatchProgress.Production(1, 0, "PO-1", at(3), null, null,
                40, 20, at(10), null);
        Step partly = OrderProgressSteps.receiving(arriving, State.DONE);
        assertThat(partly.state()).isEqualTo(State.CURRENT);
        assertThat(partly.holder().role()).isEqualTo(Role.WAREHOUSE);
    }

    @Test
    @DisplayName("released and not picked yet: picking waits for the warehouse since the release; a task names its "
            + "picker")
    void picking() {
        OrderBatchProgress.Batch released = batch("READY", 40, at(19), null, paid(), none(), List.of());
        Step waiting = OrderProgressSteps.picking(released, null);
        assertThat(waiting.state()).isEqualTo(State.CURRENT);
        assertThat(waiting.at()).isEqualTo(at(19));
        Step working = OrderProgressSteps.picking(released, new Pick("PICKING", PICKER, at(20), at(21), null, null,
                null, null, null, null));
        assertThat(working.holder().userId()).isEqualTo(PICKER);
        assertThat(OrderProgressSteps.picking(batch("READY", 40, null, null, paid(), none(), List.of()), null)
                .state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("on a booked vehicle not handed over: the vehicle is done, leaving waits for its driver")
    void onAVehicle() {
        OrderBatchProgress.Batch b = batch("IN_DELIVERY", 40, at(19), null, paid(), none(), List.of());
        List<Step> steps = OrderProgressSteps.of(order("PACKED", null, signed(), b), b, picked("COMPLETED", at(24)),
                List.of(leg("READY_TO_DISPATCH", "LOADING", at(25), null, null, null)));

        assertThat(step(steps, Key.VEHICLE).state()).isEqualTo(State.DONE);
        assertThat(step(steps, Key.VEHICLE).at()).isEqualTo(at(25));
        Step leaving = step(steps, Key.DEPARTED);
        assertThat(leaving.state()).isEqualTo(State.CURRENT);
        assertThat(leaving.holder().role()).isEqualTo(Role.DRIVER);
        assertThat(leaving.holder().name()).isEqualTo("Tài xế A");
        assertThat(step(steps, Key.IN_TRANSIT).state()).isEqualTo(State.TODO);
        assertThat(step(steps, Key.DELIVERED).expectedAt()).isEqualTo(WINDOW_END);
    }

    @Test
    @DisplayName("a planned trip with no vehicle yet: the vehicle step waits for the warehouse")
    void aPlannedTripWaits() {
        Step step = OrderProgressSteps.vehicle(picked("COMPLETED", at(24)),
                List.of(leg("READY_TO_DISPATCH", "PLANNED", null, null, null, null)));
        assertThat(step.state()).isEqualTo(State.CURRENT);
        assertThat(step.holder().role()).isEqualTo(Role.WAREHOUSE);
    }

    @Test
    @DisplayName("left without a milestone: on its way, held by the driver; delivered without one: done from when "
            + "it left")
    void onItsWay() {
        Step going = OrderProgressSteps.inTransit(List.of(leg("HANDED_OVER", "DISPATCHED", at(25), at(30), null,
                null)));
        assertThat(going.state()).isEqualTo(State.CURRENT);
        assertThat(going.at()).isEqualTo(at(30));
        Step done = OrderProgressSteps.inTransit(List.of(leg("DELIVERED", "COMPLETED", at(25), at(30), null,
                at(39))));
        assertThat(done.state()).isEqualTo(State.DONE);
        assertThat(done.at()).isEqualTo(at(30));
    }

    @Test
    @DisplayName("the order's hold is the reason on the first waiting step; an open alert otherwise")
    void stuckReasons() {
        OrderBatchProgress.Batch b = batch("AWAITING_STOCK", 0, null, null, paid(), none(), List.of("PO_NEEDED"));
        List<Step> held = OrderProgressSteps.of(order("ON_HOLD", "CREDIT", signed(), b), b, null, List.of());
        assertThat(step(held, Key.PRODUCTION).stuckReason()).isEqualTo("HOLD_CREDIT");
        assertThat(held).filteredOn(s -> s.stuckReason() != null).hasSize(1);

        List<Step> alerted = OrderProgressSteps.of(order("CONFIRMED", null, signed(), b), b, null, List.of());
        assertThat(step(alerted, Key.PRODUCTION).stuckReason()).isEqualTo("PO_NEEDED");
    }

    @Test
    @DisplayName("a failed delivery waits for Sales and says so")
    void aFailedDelivery() {
        OrderBatchProgress.Batch b = batch("IN_DELIVERY", 40, at(19), null, paid(), none(), List.of());
        List<Step> steps = OrderProgressSteps.of(order("SHIPPED", null, signed(), b), b, picked("COMPLETED", at(24)),
                List.of(leg("DELIVERY_FAILED", "COMPLETED", at(25), at(30), at(31), at(35))));
        Step delivered = step(steps, Key.DELIVERED);
        assertThat(delivered.state()).isEqualTo(State.CURRENT);
        assertThat(delivered.holder().role()).isEqualTo(Role.SALES);
        assertThat(delivered.stuckReason()).isEqualTo("DELIVERY_FAILED");
    }

    @Test
    @DisplayName("shipments arrived with a shortfall, the batch not delivered in full: Sales hold it")
    void aShortfallWaitsForSales() {
        OrderBatchProgress.Batch b = batch("IN_DELIVERY", 40, at(19), null, paid(), none(), List.of());
        Step step = OrderProgressSteps.delivered(b, List.of(leg("DELIVERED_WITH_EXCEPTIONS", "COMPLETED", at(25),
                at(30), at(31), at(35))));
        assertThat(step.state()).isEqualTo(State.CURRENT);
        assertThat(step.holder().role()).isEqualTo(Role.SALES);
    }

    @Test
    @DisplayName("a later warehouse step done marks the earlier ones done, without a moment of their own")
    void backFill() {
        OrderBatchProgress.Batch b = batch("DELIVERED", 40, at(19), at(40), paid(), none(), List.of());
        List<Step> steps = OrderProgressSteps.of(order("DELIVERED", null, signed(), b), b, null, List.of());
        assertThat(steps.subList(Key.PICKING.ordinal(), Key.DELIVERED.ordinal()))
                .allSatisfy(s -> {
                    assertThat(s.state()).isEqualTo(State.DONE);
                    assertThat(s.at()).isNull();
                });
        assertThat(step(steps, Key.PRODUCTION).state()).isEqualTo(State.SKIPPED);
    }

    @Test
    @DisplayName("a cancelled order: what was not done is skipped, nothing waits")
    void aCancelledOrder() {
        OrderBatchProgress.Batch b = batch("AWAITING_STOCK", 0, null, null, paid(), none(), List.of("PO_NEEDED"));
        List<Step> steps = OrderProgressSteps.of(order("CANCELLED", null, signed(), b), b, null, List.of());
        assertThat(steps).noneMatch(s -> s.state() == State.CURRENT || s.state() == State.TODO);
        assertThat(steps).allSatisfy(s -> assertThat(s.stuckReason()).isNull());
        assertThat(step(steps, Key.CONTRACT).state()).isEqualTo(State.DONE);
    }
}
