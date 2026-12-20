package com.stockflow.fulfillment.internal.domain;

import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.CustomerStage;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Key;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Leg;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Pick;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Party;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Stage;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.State;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps.Step;
import com.stockflow.order.api.OrderBatchProgress;
import com.stockflow.order.api.OrderBatchProgress.FollowUp;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ten steps of a delivery batch, judged from the facts (quote rework plan §8.2; LUONG-NGHIEP-VU §7.2), over the
 * realistic states SOAT-CODE-4 lists: an order not producible yet, several production orders, one closed short,
 * holds of each kind, a cancelled order and a closed batch, a shipment cancelled and made again, a batch on two
 * vehicles, deliveries with exceptions, failed deliveries, redeliveries and make-ups.
 */
class OrderProgressStepsTest {

    private static final Instant T0 = Instant.parse("2026-12-01T02:00:00Z");
    private static final UUID PICKER = UUID.randomUUID();
    private static final UUID CHECKER = UUID.randomUUID();
    private static final UUID DRIVER_A = UUID.randomUUID();
    private static final UUID DRIVER_B = UUID.randomUUID();
    private static final LocalDate NEED_BY = LocalDate.parse("2026-12-10");
    private static final LocalDate WINDOW_END = LocalDate.parse("2026-12-20");

    private static Instant at(int hours) {
        return T0.plusSeconds(hours * 3600L);
    }

    // ---- facts -------------------------------------------------------------------------------------------------------

    private static OrderBatchProgress.Contract contract(String status, Instant sent, Instant customerSigned,
                                                        Instant signed, Instant creditReview, Instant termsReview) {
        return new OrderBatchProgress.Contract("HD-1", status, sent, customerSigned, signed, creditReview, termsReview);
    }

    private static OrderBatchProgress.Contract signed() {
        return contract("SIGNED", at(0), at(0), at(1), null, null);
    }

    private static final OrderBatchProgress.Payment PAID = new OrderBatchProgress.Payment(1, 1, false, null, at(2));
    private static final OrderBatchProgress.Payment DUE_ON_SIGNING = new OrderBatchProgress.Payment(1, 0, true,
            LocalDate.parse("2026-12-03"), null);

    private static OrderBatchProgress.Production production(int orders, int drafts, int atProducer, int atDock,
                                                            int finished, int closedShort, Instant arrived,
                                                            Instant dockSince, Instant receivedInFull) {
        return new OrderBatchProgress.Production(orders, drafts, atProducer, atDock, finished, closedShort, "PO-1",
                at(3), NEED_BY, LocalDate.parse("2026-12-08"), 40, 0, arrived, dockSince, receivedInFull);
    }

    private static final OrderBatchProgress.Production NONE = OrderBatchProgress.Production.none();
    private static final OrderBatchProgress.Production RECEIVED = production(1, 0, 0, 0, 1, 0, at(10), null, at(11));

    /** A batch, changed by its withers. */
    private record B(String state, int held, Instant released, Instant delivered, OrderBatchProgress.Payment payment,
                     OrderBatchProgress.Production production, List<String> alerts, List<FollowUp> followUps) {

        static B awaitingStock() {
            return new B("AWAITING_STOCK", 0, null, null, PAID, NONE, List.of(), List.of());
        }

        static B inDelivery() {
            return new B("IN_DELIVERY", 40, at(19), null, PAID, RECEIVED, List.of(), List.of());
        }

        B state(String s) { return new B(s, held, released, delivered, payment, production, alerts, followUps); }
        B held(int h) { return new B(state, h, released, delivered, payment, production, alerts, followUps); }
        B released(Instant r) { return new B(state, held, r, delivered, payment, production, alerts, followUps); }
        B delivered(Instant d) { return new B(state, held, released, d, payment, production, alerts, followUps); }
        B payment(OrderBatchProgress.Payment p) { return new B(state, held, released, delivered, p, production, alerts, followUps); }
        B production(OrderBatchProgress.Production p) { return new B(state, held, released, delivered, payment, p, alerts, followUps); }
        B alerts(String... a) { return new B(state, held, released, delivered, payment, production, List.of(a), followUps); }
        B followUps(FollowUp... f) { return new B(state, held, released, delivered, payment, production, alerts, List.of(f)); }

        OrderBatchProgress.Batch build() {
            return new OrderBatchProgress.Batch(UUID.randomUUID(), 1, LocalDate.parse("2026-12-15"), WINDOW_END,
                    state, false, 40, held, released, delivered, payment, production, alerts, followUps);
        }
    }

    /** An order, changed by its withers. */
    private record O(String status, String hold, boolean producible, boolean warehouse,
                     OrderBatchProgress.Contract contract) {

        static O confirmed() {
            return new O("CONFIRMED", null, true, true, signed());
        }

        O status(String s, boolean p) { return new O(s, hold, p, warehouse, contract); }
        O hold(String h) { return new O("ON_HOLD", h, false, warehouse, contract); }
        O noWarehouse() { return new O(status, hold, producible, false, contract); }
        O contract(OrderBatchProgress.Contract c) { return new O(status, hold, producible, warehouse, c); }

        OrderBatchProgress.Progress build(OrderBatchProgress.Batch batch) {
            return new OrderBatchProgress.Progress(UUID.randomUUID(), "SO-1", UUID.randomUUID(), status, hold,
                    hold == null ? null : at(5), producible, warehouse, contract, List.of(batch));
        }
    }

    private static Pick pick(String status, String packStatus, boolean followUp) {
        boolean picked = "PICKED".equals(status);
        return new Pick(status, PICKER, at(20), at(21), picked ? at(22) : null, null, packStatus, CHECKER,
                packStatus == null ? null : at(23), "COMPLETED".equals(packStatus) ? at(24) : null, followUp);
    }

    private static final Pick CHECKED = pick("PICKED", "COMPLETED", false);

    private static Leg leg(String shipment, String load, Instant vehicle, Instant left, Instant onTheWay,
                           Instant outcome, UUID driver, String name, boolean followUp) {
        return new Leg(UUID.randomUUID(), shipment, left, outcome, load, vehicle, left, driver, name, onTheWay, null,
                followUp);
    }

    private static Leg delivered(String status) {
        return leg(status, "COMPLETED", at(25), at(30), at(31), at(35), DRIVER_A, "Tài xế A", false);
    }

    private static Leg onTheWay(UUID driver, String name, boolean followUp) {
        return leg("HANDED_OVER", "DISPATCHED", at(40), at(41), at(42), null, driver, name, followUp);
    }

    private static Leg boarded(UUID driver, String name) {
        return leg("READY_TO_DISPATCH", "ASSIGNED", at(36), null, null, null, driver, name, false);
    }

    private static FollowUp follow(String kind, String stage) {
        return new FollowUp(kind, stage, at(37));
    }

    private static Step step(List<Step> steps, Key key) {
        return steps.get(key.ordinal());
    }

    // ---- the table -----------------------------------------------------------------------------------------------

    /** What a step should read: its state, its holder's party (null for none) and its reason (null for none). */
    private record Expect(State state, Party party, String reason) {
    }

    private static Expect is(State state) {
        return new Expect(state, null, null);
    }

    private static Expect current(Party party) {
        return new Expect(State.CURRENT, party, null);
    }

    private static Expect current(Party party, String reason) {
        return new Expect(State.CURRENT, party, reason);
    }

    private static Arguments row(String name, O order, B batch, List<Pick> picks, List<Leg> legs,
                                 Object... expectations) {
        if (expectations.length % 2 != 0) {
            throw new IllegalArgumentException("expectations come in pairs of a step and what is expected of it");
        }
        Map<Key, Expect> expected = new LinkedHashMap<>();
        for (int i = 0; i + 1 < expectations.length; i += 2) {
            expected.put((Key) expectations[i], (Expect) expectations[i + 1]);
        }
        return Arguments.of(Named.of(name, new Object[]{order, batch, picks, legs}), expected);
    }

    static Stream<Arguments> states() {
        List<Arguments> rows = new ArrayList<>();
        // SOAT-CODE-4 #1: nothing can be produced yet.
        rows.add(row("payment due on signing: the customer pays, production is not known yet",
                O.confirmed().status("PENDING_PAYMENT", false).noWarehouse(), B.awaitingStock().payment(DUE_ON_SIGNING),
                List.of(), List.of(),
                Key.PAYMENT, current(Party.CUSTOMER), Key.PRODUCTION, is(State.TODO), Key.RECEIVING, is(State.TODO)));
        rows.add(row("confirmed, no shipping warehouse chosen: the coordinator chooses it (18/12), stuck until then",
                O.confirmed().noWarehouse(), B.awaitingStock(), List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCTION_COORDINATOR,
                        OrderProgressSteps.SHIPPING_WAREHOUSE_NOT_CHOSEN)));
        rows.add(row("confirmed, short at its warehouse: the coordinator draws one up",
                O.confirmed(), B.awaitingStock().held(10), List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCTION_COORDINATOR), Key.RECEIVING, is(State.TODO)));
        rows.add(row("stock covers it: production and receiving skipped",
                O.confirmed(), B.awaitingStock().state("READY").held(40), List.of(), List.of(),
                Key.PRODUCTION, is(State.SKIPPED), Key.RECEIVING, is(State.SKIPPED), Key.PICKING, is(State.TODO)));
        // #2: several production orders.
        rows.add(row("two production orders, one received and one at its producer: the producer holds it",
                O.confirmed().status("AWAITING_STOCK", true), B.awaitingStock().held(20)
                        .production(production(2, 0, 1, 0, 1, 0, null, null, null)), List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCER), Key.RECEIVING, is(State.TODO)));
        rows.add(row("one sent, one still a draft: the coordinator, who has a draft to send",
                O.confirmed().status("AWAITING_STOCK", true),
                B.awaitingStock().production(production(2, 1, 1, 0, 0, 0, null, null, null)), List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCTION_COORDINATOR)));
        rows.add(row("one at the dock, the other received: production done, receiving the warehouse's",
                O.confirmed().status("AWAITING_STOCK", true),
                B.awaitingStock().held(20).production(production(2, 0, 0, 1, 1, 0, at(12), at(12), null)),
                List.of(), List.of(),
                Key.PRODUCTION, is(State.DONE), Key.RECEIVING, current(Party.WAREHOUSE)));
        rows.add(row("several receipts: received in part, nothing at the dock - the producer still owes the rest",
                O.confirmed().status("AWAITING_STOCK", true),
                B.awaitingStock().held(20).production(production(1, 0, 1, 0, 0, 0, null, null, null)), List.of(),
                List.of(),
                Key.PRODUCTION, current(Party.PRODUCER), Key.RECEIVING, is(State.TODO)));
        // #3: closed short.
        rows.add(row("closed short, nothing replaces it: the coordinator again, nothing received in full",
                O.confirmed().status("AWAITING_STOCK", true),
                B.awaitingStock().held(30).production(production(1, 0, 0, 0, 1, 1, at(10), null, at(11))),
                List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCTION_COORDINATOR, OrderProgressSteps.PRODUCTION_CLOSED_SHORT),
                Key.RECEIVING, is(State.TODO)));
        rows.add(row("closed short and redrawn: the new one is at its producer",
                O.confirmed().status("AWAITING_STOCK", true),
                B.awaitingStock().held(30).production(production(2, 0, 1, 0, 1, 1, null, null, null)), List.of(),
                List.of(),
                Key.PRODUCTION, current(Party.PRODUCER), Key.RECEIVING, is(State.TODO)));
        rows.add(row("closed short but the stock covers the rest: received",
                O.confirmed(), B.awaitingStock().state("READY").held(40)
                        .production(production(1, 0, 0, 0, 1, 1, at(10), null, at(11))), List.of(), List.of(),
                Key.PRODUCTION, is(State.DONE), Key.RECEIVING, is(State.DONE)));
        // #4: contract holders.
        rows.add(row("the customer signed on the portal: the company's signer signs next",
                O.confirmed().status("PENDING_CONTRACT", false).contract(contract("CUSTOMER_SIGNED", at(0), at(1),
                        null, null, null)), B.awaitingStock().state(null), List.of(), List.of(),
                Key.CONTRACT, current(Party.SALES_MANAGER), Key.PAYMENT, is(State.TODO)));
        rows.add(row("a draft in credit review: accounting holds it",
                O.confirmed().status("DRAFT", false).contract(contract("DRAFT", null, null, null, at(0), null)),
                B.awaitingStock().state(null), List.of(), List.of(), Key.CONTRACT, current(Party.ACCOUNTANT)));
        rows.add(row("a draft whose terms wait for review: the Sales Manager",
                O.confirmed().status("DRAFT", false).contract(contract("DRAFT", null, null, null, null, at(0))),
                B.awaitingStock().state(null), List.of(), List.of(), Key.CONTRACT, current(Party.SALES_MANAGER)));
        rows.add(row("sent and not signed: the customer",
                O.confirmed().status("PENDING_CONTRACT", false).contract(contract("SENT", at(0), null, null, null,
                        null)), B.awaitingStock().state(null), List.of(), List.of(), Key.CONTRACT,
                current(Party.CUSTOMER)));
        // Holds of each kind.
        rows.add(row("on hold for credit at signing: accounting holds what comes next",
                O.confirmed().noWarehouse().hold("CREDIT"), B.awaitingStock(), List.of(), List.of(),
                Key.PRODUCTION, current(Party.ACCOUNTANT, "HOLD_CREDIT"), Key.PICKING, is(State.TODO)));
        rows.add(row("a short pick holds it for the warehouse, its picker named",
                O.confirmed().hold("INVENTORY"), B.inDelivery().state("READY"),
                List.of(pick("PICKING", null, false)), List.of(),
                Key.PICKING, current(Party.WAREHOUSE, "HOLD_INVENTORY")));
        rows.add(row("a shipment cancelled before dispatch: the check reopened waits for the warehouse",
                O.confirmed().hold("INVENTORY"), B.inDelivery().state("READY"),
                List.of(pick("PICKED", "IN_PROGRESS", false)), List.of(),
                Key.CARTON_CHECK, current(Party.WAREHOUSE, "HOLD_INVENTORY"), Key.VEHICLE, is(State.TODO)));
        rows.add(row("re-made after the cancellation: the new shipment on its vehicle",
                O.confirmed().status("PACKED", true), B.inDelivery().state("READY"), List.of(CHECKED),
                List.of(boarded(DRIVER_B, "Tài xế B")),
                Key.CARTON_CHECK, is(State.DONE), Key.VEHICLE, is(State.DONE), Key.DEPARTED, current(Party.DRIVER)));
        rows.add(row("held for an address on its booked vehicle: Sales, not the driver",
                O.confirmed().hold("ADDRESS"), B.inDelivery().state("READY"), List.of(CHECKED),
                List.of(boarded(DRIVER_B, "Tài xế B")),
                Key.DEPARTED, current(Party.SALES, "HOLD_ADDRESS")));
        rows.add(row("held while the producer makes the goods: the producer goes on",
                O.confirmed().hold("CUSTOMER"), B.awaitingStock().production(production(1, 0, 1, 0, 0, 0, null,
                        null, null)), List.of(), List.of(),
                Key.PRODUCTION, current(Party.PRODUCER, "HOLD_CUSTOMER")));
        rows.add(row("held after its goods left: nothing of this batch is stopped",
                O.confirmed().hold("OTHER"), B.inDelivery(), List.of(CHECKED),
                List.of(onTheWay(DRIVER_A, "Tài xế A", false)),
                Key.DELIVERED, current(Party.DRIVER)));
        // #6: two vehicles.
        rows.add(row("on two vehicles, one delivered, the other not left: the other's driver at every later step",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.inDelivery(), List.of(CHECKED),
                List.of(delivered("DELIVERED"), boarded(DRIVER_B, "Tài xế B")),
                Key.DEPARTED, current(Party.DRIVER), Key.IN_TRANSIT, current(Party.DRIVER),
                Key.DELIVERED, current(Party.DRIVER)));
        rows.add(row("on two vehicles, one delivered, the other on its way",
                O.confirmed().status("SHIPPED", false), B.inDelivery(), List.of(CHECKED),
                List.of(delivered("DELIVERED"), onTheWay(DRIVER_B, "Tài xế B", false)),
                Key.DEPARTED, is(State.DONE), Key.IN_TRANSIT, is(State.DONE), Key.DELIVERED, current(Party.DRIVER)));
        // After a delivery that did not end the batch.
        rows.add(row("delivered with exceptions, the card waiting for Sales",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("SHORTFALL_CARD",
                        "AWAITING_SALES")), List.of(CHECKED), List.of(delivered("DELIVERED_WITH_EXCEPTIONS")),
                Key.DELIVERED, current(Party.SALES, OrderProgressSteps.DELIVERY_SHORTFALL)));
        rows.add(row("a failed delivery with its case open: Sales decide",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("FAILURE_CASE",
                        "AWAITING_SALES")), List.of(CHECKED), List.of(delivered("DELIVERY_FAILED")),
                Key.DELIVERED, current(Party.SALES, OrderProgressSteps.DELIVERY_FAILED)));
        rows.add(row("goods kept for the customer: the customer names the day",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("FAILURE_CASE",
                        "AWAITING_CUSTOMER")), List.of(CHECKED), List.of(delivered("DELIVERY_FAILED")),
                Key.DELIVERED, current(Party.CUSTOMER)));
        rows.add(row("redelivery decided, the goods not received back: the warehouse, no failure reason",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("FAILURE_CASE",
                        "AWAITING_GOODS_BACK")), List.of(CHECKED), List.of(delivered("DELIVERY_FAILED")),
                Key.DELIVERED, current(Party.WAREHOUSE)));
        rows.add(row("redelivery released, its pick being picked: the warehouse",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("FAILURE_CASE", "RELEASED")),
                List.of(CHECKED, pick("PICKING", null, true)), List.of(delivered("RETURNED")),
                Key.DELIVERED, current(Party.WAREHOUSE), Key.PICKING, is(State.DONE)));
        rows.add(row("redelivery handed over: its driver",
                O.confirmed().status("SHIPPED", false), B.inDelivery().followUps(follow("FAILURE_CASE", "RELEASED")),
                List.of(CHECKED, pick("PICKED", "COMPLETED", true)),
                List.of(delivered("RETURNED"), onTheWay(DRIVER_B, "Tài xế B", true)),
                Key.DELIVERED, current(Party.DRIVER), Key.DEPARTED, is(State.DONE)));
        rows.add(row("make-up carried out, waiting for its release: the warehouse",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.inDelivery().followUps(follow("SHORTFALL_CARD",
                        "AWAITING_RELEASE")), List.of(CHECKED), List.of(delivered("DELIVERED_WITH_EXCEPTIONS")),
                Key.DELIVERED, current(Party.WAREHOUSE)));
        rows.add(row("make-up handed over: on its way with its driver",
                O.confirmed().status("SHIPPED", false), B.inDelivery(),
                List.of(CHECKED, pick("PICKED", "COMPLETED", true)),
                List.of(delivered("DELIVERED_WITH_EXCEPTIONS"), onTheWay(DRIVER_B, "Tài xế B", true)),
                Key.DELIVERED, current(Party.DRIVER)));
        rows.add(row("a failure of before, with no case: Sales, as before",
                O.confirmed().status("SHIPPED", false), B.inDelivery(), List.of(CHECKED),
                List.of(delivered("DELIVERY_FAILED")),
                Key.DELIVERED, current(Party.SALES, OrderProgressSteps.DELIVERY_FAILED)));
        rows.add(row("shipments arrived, part of the batch still to ship: the warehouse",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.inDelivery(), List.of(CHECKED),
                List.of(delivered("DELIVERED")), Key.DELIVERED, current(Party.WAREHOUSE)));
        // Ends.
        rows.add(row("a cancelled order: nothing waits",
                O.confirmed().status("CANCELLED", false), B.awaitingStock().state("CLOSED").alerts("PO_NEEDED"),
                List.of(), List.of(),
                Key.CONTRACT, is(State.DONE), Key.PRODUCTION, is(State.SKIPPED), Key.DELIVERED, is(State.SKIPPED)));
        rows.add(row("#7 the rest closed after part of it arrived: delivered stays done",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.inDelivery().state("CLOSED"), List.of(CHECKED),
                List.of(delivered("DELIVERED")), Key.DELIVERED, is(State.DONE)));
        rows.add(row("the rest closed before anything left: delivered skipped",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.awaitingStock().state("CLOSED").held(10),
                List.of(), List.of(), Key.PRODUCTION, is(State.SKIPPED), Key.DELIVERED, is(State.SKIPPED)));
        // Multi-batch at different stages: each batch is judged on its own facts.
        rows.add(row("a later batch released and being picked while an earlier one was delivered",
                O.confirmed().status("PARTIALLY_FULFILLED", true), B.inDelivery().state("READY"),
                List.of(pick("PICKING", null, false)), List.of(),
                Key.PRODUCTION, is(State.DONE), Key.RECEIVING, is(State.DONE), Key.PICKING, current(Party.WAREHOUSE),
                Key.DELIVERED, is(State.TODO)));
        rows.add(row("a production alert goes on production",
                O.confirmed(), B.awaitingStock().payment(DUE_ON_SIGNING).alerts("PO_NEEDED"), List.of(), List.of(),
                Key.PAYMENT, current(Party.CUSTOMER), Key.PRODUCTION, current(Party.PRODUCTION_COORDINATOR,
                        "PO_NEEDED")));
        return rows.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("states")
    @DisplayName("each realistic state: the step's state, holder and reason; one reason at most")
    void judgesTheState(Object[] facts, Map<Key, Expect> expected) {
        O order = (O) facts[0];
        OrderBatchProgress.Batch batch = ((B) facts[1]).build();
        @SuppressWarnings("unchecked") List<Pick> picks = (List<Pick>) facts[2];
        @SuppressWarnings("unchecked") List<Leg> legs = (List<Leg>) facts[3];
        List<Step> steps = OrderProgressSteps.of(order.build(batch), batch, picks, legs);

        assertThat(steps).extracting(Step::key).containsExactly(Key.values());
        expected.forEach((key, expect) -> {
            Step step = step(steps, key);
            assertThat(step.state()).as(key + " state").isEqualTo(expect.state());
            assertThat(step.holder() == null ? null : step.holder().party()).as(key + " holder")
                    .isEqualTo(expect.party());
            assertThat(step.stuckReason()).as(key + " reason").isEqualTo(expect.reason());
        });
        assertThat(steps).filteredOn(s -> s.stuckReason() != null).hasSizeLessThanOrEqualTo(1);
        assertThat(steps).allSatisfy(s -> assertThat(s.holder() == null).as(s.key() + ": a holder iff current")
                .isEqualTo(s.state() != State.CURRENT));
    }

    // ---- moments and names -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("a delivered batch: all ten steps done, each with its moment")
    void aDeliveredBatchIsDoneThroughout() {
        OrderBatchProgress.Batch b = B.inDelivery().state("DELIVERED").delivered(at(40)).build();
        List<Step> steps = OrderProgressSteps.of(O.confirmed().status("DELIVERED", false).build(b), b,
                List.of(CHECKED), List.of(leg("DELIVERED", "COMPLETED", at(25), at(30), at(31), at(39), DRIVER_A,
                        "Tài xế A", false)));

        assertThat(steps).allSatisfy(s -> {
            assertThat(s.state()).as(s.key().name()).isEqualTo(State.DONE);
            assertThat(s.at()).as(s.key().name()).isNotNull();
        });
        assertThat(steps).extracting(Step::at).containsExactly(at(1), at(2), at(10), at(11), at(22), at(24), at(25),
                at(30), at(31), at(40));
    }

    @Test
    @DisplayName("a hold's step waits since the hold; the producer's step since it was sent, by its expected day")
    void moments() {
        OrderBatchProgress.Batch b = B.awaitingStock().build();
        Step held = step(OrderProgressSteps.of(O.confirmed().hold("CREDIT").build(b), b, List.of(), List.of()),
                Key.PRODUCTION);
        assertThat(held.at()).isEqualTo(at(5));

        OrderBatchProgress.Batch making = B.awaitingStock().production(production(1, 0, 1, 0, 0, 0, null, null,
                null)).build();
        Step producer = step(OrderProgressSteps.of(O.confirmed().build(making), making, List.of(), List.of()),
                Key.PRODUCTION);
        assertThat(producer.at()).isEqualTo(at(3));
        assertThat(producer.expectedAt()).isEqualTo(LocalDate.parse("2026-12-08"));
    }

    @Test
    @DisplayName("the driver and the picker are named by the step holding them")
    void names() {
        OrderBatchProgress.Batch b = B.inDelivery().build();
        List<Step> steps = OrderProgressSteps.of(O.confirmed().status("PACKED", true).build(b), b, List.of(CHECKED),
                List.of(boarded(DRIVER_B, "Tài xế B")));
        assertThat(step(steps, Key.DEPARTED).holder().name()).isEqualTo("Tài xế B");
        assertThat(step(steps, Key.DEPARTED).holder().userId()).isEqualTo(DRIVER_B);

        OrderBatchProgress.Batch released = B.inDelivery().state("READY").build();
        Step picking = step(OrderProgressSteps.of(O.confirmed().status("PICKING", true).build(released), released,
                List.of(pick("PICKING", null, false)), List.of()), Key.PICKING);
        assertThat(picking.holder().userId()).isEqualTo(PICKER);
    }

    @Test
    @DisplayName("a draft order with no batch: one batch for the whole order, the contract Sales'")
    void aWholeOrder() {
        OrderBatchProgress.Batch whole = new OrderBatchProgress.Batch(null, 0, null, null, null, false, 0, 0, null,
                null, new OrderBatchProgress.Payment(0, 0, false, null, null), NONE, List.of(), List.of());
        OrderBatchProgress.Progress order = new OrderBatchProgress.Progress(UUID.randomUUID(), "SO-1",
                UUID.randomUUID(), "DRAFT", null, null, false, false, null, List.of(whole));
        List<Step> steps = OrderProgressSteps.of(order, whole, List.of(), List.of());
        assertThat(step(steps, Key.CONTRACT).state()).isEqualTo(State.CURRENT);
        assertThat(step(steps, Key.CONTRACT).holder().party()).isEqualTo(Party.SALES);
        assertThat(steps.subList(1, 10)).allSatisfy(s -> assertThat(s.state()).isEqualTo(State.TODO));
    }

    // ---- the customer's stages ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("the customer reads five stages; a stage waits for them only when they hold it")
    void customerStages() {
        OrderBatchProgress.Batch b = B.awaitingStock().state(null).build();
        List<CustomerStage> sent = OrderProgressSteps.forCustomer(OrderProgressSteps.of(O.confirmed()
                .status("PENDING_CONTRACT", false).contract(contract("SENT", at(0), null, null, null, null)).build(b),
                b, List.of(), List.of()));
        assertThat(sent).extracting(CustomerStage::stage).containsExactly(Stage.values());
        assertThat(sent.get(0).state()).isEqualTo(State.CURRENT);
        assertThat(sent.get(0).yourTurn()).isTrue();

        List<CustomerStage> signedByThem = OrderProgressSteps.forCustomer(OrderProgressSteps.of(O.confirmed()
                .status("PENDING_CONTRACT", false).contract(contract("CUSTOMER_SIGNED", at(0), at(1), null, null,
                        null)).build(b), b, List.of(), List.of()));
        assertThat(signedByThem.get(0).yourTurn()).as("signed by them, the company signs next").isFalse();

        OrderBatchProgress.Batch credit = B.awaitingStock().build();
        List<CustomerStage> held = OrderProgressSteps.forCustomer(OrderProgressSteps.of(O.confirmed().noWarehouse()
                .hold("CREDIT").build(credit), credit, List.of(), List.of()));
        assertThat(held.get(Stage.PREPARING.ordinal()).state()).isEqualTo(State.CURRENT);
        assertThat(held).noneMatch(CustomerStage::yourTurn);

        OrderBatchProgress.Batch fromStock = B.inDelivery().state("READY").production(NONE).build();
        List<CustomerStage> picking = OrderProgressSteps.forCustomer(OrderProgressSteps.of(O.confirmed()
                .status("PICKING", true).build(fromStock), fromStock, List.of(pick("PICKING", null, false)),
                List.of()));
        assertThat(picking.get(Stage.PREPARING.ordinal()).state()).as("stock or production, the same stage")
                .isEqualTo(State.CURRENT);
        assertThat(picking.get(Stage.PREPARING.ordinal()).at()).isEqualTo(at(21));
        assertThat(picking.get(Stage.DELIVERED.ordinal()).expectedAt()).isEqualTo(WINDOW_END);

        OrderBatchProgress.Batch done = B.inDelivery().state("DELIVERED").delivered(at(40)).build();
        List<CustomerStage> delivered = OrderProgressSteps.forCustomer(OrderProgressSteps.of(O.confirmed()
                .status("DELIVERED", false).build(done), done, List.of(CHECKED), List.of(delivered("DELIVERED"))));
        assertThat(delivered).allSatisfy(s -> assertThat(s.state()).isEqualTo(State.DONE));
        assertThat(delivered.get(Stage.SHIPPING.ordinal()).at()).isEqualTo(at(31));
    }
}
