package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.domain.Money;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.PackingCompletion;
import com.stockflow.fulfillment.internal.domain.CartonCheck;
import com.stockflow.fulfillment.internal.domain.PackStatus;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.PickStatus;
import com.stockflow.fulfillment.internal.entity.PackJpaEntity;
import com.stockflow.fulfillment.internal.entity.PickJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.CartonCheckStore;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.CartonSpec;
import com.stockflow.inventory.api.InventoryControlService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.payment.api.InstallmentStanding;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What {@link CartonCheckService} decides around the pure {@link CartonCheck} (team plan 4C-6): when the first label
 * locks the order, what the payment warning says, how a completion is replayed and who may print a label again. The
 * rules themselves are CartonCheckTest's, the flow over HTTP and the database the station integration test's.
 */
class CartonCheckServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-13T08:00:00Z");
    private static final UUID WAREHOUSE = UUID.randomUUID();

    private final PickJpaRepository picks = mock(PickJpaRepository.class);
    private final PackJpaRepository packs = mock(PackJpaRepository.class);
    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final CartonCheckStore store = mock(CartonCheckStore.class);
    private final OrderService orders = mock(OrderService.class);
    private final InventoryControlService itemControls = mock(InventoryControlService.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final ShipmentTimeline timeline = mock(ShipmentTimeline.class);
    private final com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository planMembers =
            mock(com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository.class);
    private final LoadPlanReleases loadPlans = mock(LoadPlanReleases.class);
    private final PlanVehicles planVehicles = mock(PlanVehicles.class);
    private final CartonMeasures measures = new CartonMeasures(itemControls,
            mock(PackageJpaRepository.class), planMembers,
            mock(com.stockflow.fulfillment.internal.repository.DispatchLoadPackageJpaRepository.class), 6000);
    /** Every carton asked about was received in this carton (they are all SKU-A here): the spec by LPN. */
    private static org.mockito.stubbing.Answer<java.util.Map<String, CartonSpec>> everyLpn(CartonSpec spec) {
        return call -> {
            java.util.Map<String, CartonSpec> specs = new java.util.HashMap<>();
            java.util.Collection<String> lpns = call.getArgument(0);
            if (lpns != null) {   // null while Mockito re-stubs with any()
                lpns.forEach(lpn -> specs.put(lpn, spec));
            }
            return specs;
        };
    }

    private final LabelledCartons labelledCartons = mock(LabelledCartons.class);
    private final com.stockflow.fulfillment.internal.repository.PickLineJpaRepository pickLines =
            mock(com.stockflow.fulfillment.internal.repository.PickLineJpaRepository.class);
    private final com.stockflow.order.api.OrderReservations orderReservations =
            mock(com.stockflow.order.api.OrderReservations.class);
    private final PickLists pickLists = mock(PickLists.class);
    private final ForeignCartonReports foreignCartons = mock(ForeignCartonReports.class);
    private final PaymentDueReports paymentDueReports = mock(PaymentDueReports.class);
    private final com.stockflow.order.api.CartonRemovals cartonRemovals =
            mock(com.stockflow.order.api.CartonRemovals.class);
    private final CartonPrintSetPdf printSetPdf = mock(CartonPrintSetPdf.class);
    private final CartonCheckService service = new CartonCheckService(picks, packs, mock(PackageJpaRepository.class),
            shipments, store, orders, measures, payments, identities, mock(WarehouseService.class), timeline,
            Clock.fixed(NOW, ZoneOffset.UTC), loadPlans, planVehicles, labelledCartons, pickLines, orderReservations,
            pickLists, foreignCartons, paymentDueReports, cartonRemovals, printSetPdf);

    private final UUID worker = UUID.randomUUID();
    private final UUID otherWorker = UUID.randomUUID();
    private final CurrentUser actor = user(worker, Set.of());
    private final CurrentUser colleague = user(otherWorker, Set.of());
    private final CurrentUser manager = user(UUID.randomUUID(),
            Set.of(PermissionCode.of(FulfillmentPermissions.PACKING, Action.APPROVE)));

    /** Holds the permission to hand a session over (08 BR-12): the warehouse manager's. */
    private final CurrentUser assigner = user(UUID.randomUUID(),
            Set.of(PermissionCode.of(FulfillmentPermissions.PACKING, Action.APPROVE),
                    PermissionCode.of(FulfillmentPermissions.PACKING_ASSIGNMENT, Action.UPDATE)));

    private final UUID orderId = UUID.randomUUID();
    private final UUID lineId = UUID.randomUUID();
    /** The pick line that took LPN-2. */
    private final UUID secondPickLine = UUID.randomUUID();
    private PickJpaEntity pick;
    private PackJpaEntity pack;
    private CartonCheck check;

    /** Issue the labels, then scan each CHECKED carton's label against it: what "labelled" meant before the second scan. */
    private void labelAndScan(List<String> lpns) {
        var session = service.label(pick.getId(), lpns, actor);
        session.cartons().stream().filter(c -> "CHECKED".equals(c.status()) && c.labelBarcode() != null)
                .forEach(c -> service.scanLabel(pick.getId(), c.lpn(), c.labelBarcode(), actor));
        // XUAT3-KT: the set is printed, which is what "Đã kiểm thùng" asks of a carton.
        service.printSet(pick.getId(), actor);
    }

    private static CurrentUser user(UUID id, Set<PermissionCode> permissions) {
        return new CurrentUser(id, "u-" + id, Set.of(Role.WAREHOUSE_STAFF), permissions, DataScope.ALL, Set.of(),
                Set.of());
    }

    @BeforeEach
    void aPickedTaskWithTwoCartonsOfOneLine() {
        pick = new PickJpaEntity(UUID.randomUUID(), orderId, "SO-0001", WAREHOUSE, PickStatus.PENDING);
        pick.assign(worker, NOW.minusSeconds(300));
        pick.start(worker, NOW.minusSeconds(240));
        pick.complete(worker, NOW.minusSeconds(120));
        pack = new PackJpaEntity(UUID.randomUUID(), pick.getId(), PackStatus.PENDING, null);
        check = new CartonCheck(pack.getId(), "SO-0001", PackStatus.PENDING, null, null, null, null, List.of(), 0);
        when(picks.lockById(pick.getId())).thenReturn(Optional.of(pick));
        when(picks.findById(pick.getId())).thenReturn(Optional.of(pick));
        when(packs.findByPickId(pick.getId())).thenReturn(Optional.of(pack));
        when(store.load(any(), any(), any())).thenReturn(check);
        when(store.pickedCartons(pick.getId())).thenReturn(List.of(
                new CartonCheck.PickedCarton(UUID.randomUUID(), "LPN-1", lineId, "SKU-A", null, 10),
                new CartonCheck.PickedCarton(secondPickLine, "LPN-2", lineId, "SKU-A", null, 10)));
        orderIs(order(OrderStatus.PICKING, BigDecimal.ZERO));
        when(itemControls.cartonSpecsOfLpns(any())).thenAnswer(everyLpn(new CartonSpec("SKU-A", "CARTON", 10,
                new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("40"), new BigDecimal("12"), true)));
        when(payments.installmentStanding(any())).thenReturn(InstallmentStanding.none(orderId));
        when(shipments.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(shipments.findByPackIdOrderByReadyAtAscIdAsc(any())).thenReturn(List.of());
        when(identities.displayNames(any())).thenReturn(java.util.Map.of());
    }

    private OrderSummary order(OrderStatus status, BigDecimal dueBeforeHandover) {
        return order(status, dueBeforeHandover, null);
    }

    private OrderSummary order(OrderStatus status, BigDecimal dueBeforeHandover,
                               com.stockflow.order.api.HoldReason holdReason) {
        var line = new OrderSummary.LineSummary(lineId, "SKU-A", 20, Money.vnd(10_000), Money.vnd(200_000), List.of());
        var lifecycle = new OrderSummary.Lifecycle(holdReason, null, null, null, null, null, null, null, null,
                new BigDecimal("200000"), dueBeforeHandover, List.of(),
                List.of(), true);
        return new OrderSummary(orderId, "SO-0001", UUID.randomUUID(), status, Money.vnd(200_000), List.of(line), NOW,
                null, null, null, "Ms Lan", null, "0900000001", null, null, WAREHOUSE, NOW, null,
                lifecycle);
    }

    private OrderSummary orderWithoutPartial() {
        var line = new OrderSummary.LineSummary(lineId, "SKU-A", 20, Money.vnd(10_000), Money.vnd(200_000), List.of());
        var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                new BigDecimal("200000"), BigDecimal.ZERO, List.of(), List.of(), false);
        return new OrderSummary(orderId, "SO-0001", UUID.randomUUID(), OrderStatus.PICKING, Money.vnd(200_000),
                List.of(line), NOW, null, null, null, "Ms Lan", null, "0900000001", null, null, WAREHOUSE, NOW, null,
                lifecycle);
    }

    private void orderIs(OrderSummary order) {
        when(orders.findById(orderId)).thenReturn(Optional.of(order));
        when(orders.markPacked(any(), any())).thenReturn(order);
        when(orders.markPartlyPacked(any(), any())).thenReturn(order);
    }

    private void started() {
        service.start(pick.getId(), actor);
    }

    @Nested
    @DisplayName("no label locks the order (owner decision LC-KHOA2-0212)")
    class FirstLabel {

        @Test
        @DisplayName("issuing and scanning labels never calls recordFirstLabel")
        void onlyWhenSomethingIsLabelled() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            verify(orders, never()).recordFirstLabel(any());

            labelAndScan(null);

            verify(orders, never()).recordFirstLabel(any());
            assertThat(check.carton("LPN-1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
        }

        @Test
        @DisplayName("a label that fails (no carton spec size) locks nothing")
        void refusedLabelDoesNotLock() {
            when(itemControls.cartonSpecsOfLpns(any())).thenReturn(java.util.Map.of());
            started();
            service.check(pick.getId(), "LPN-1", actor);

            assertThat(refusal(() -> service.label(pick.getId(), null, actor)).errorCode())
                    .isEqualTo(ErrorCode.CARTON_SPEC_UNMEASURED);

            verify(orders, never()).recordFirstLabel(any());
        }

        @Test
        @DisplayName("naming only labelled cartons again labels nothing, so locks nothing a second time")
        void repeatedLabelDoesNotLockAgain() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            labelAndScan(List.of("LPN-1"));
            labelAndScan(List.of("LPN-1"));

            verify(orders, never()).recordFirstLabel(any());
        }

        @Test
        @DisplayName("the order is no longer workable (already PACKED, no replacement check): PACK_STATE_CONFLICT")
        void orderNotWorkable() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            orderIs(order(OrderStatus.PACKED, BigDecimal.ZERO));

            assertThat(refusal(() -> service.label(pick.getId(), null, actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
            verify(orders, never()).recordFirstLabel(any());
        }
    }

    @Nested
    @DisplayName("the payment warning of a completion (08 §4.4 step 9, BR-11)")
    class PaymentWarning {

        private void everythingLabelled() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
        }

        @Test
        @DisplayName("an order without a contract warns with what its terms want before the goods leave")
        void nonContractOrder() {
            everythingLabelled();
            orderIs(order(OrderStatus.PICKING, new BigDecimal("150000")));

            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);

            assertThat(done.paymentDue()).isNotNull();
            assertThat(done.paymentDue().amount()).isEqualByComparingTo("150000");
            assertThat(done.paymentDue().currency()).isEqualTo("VND");
            assertThat(done.shipmentId()).isNotNull();
            // RTM-PAYNOTIFY: the warehouse managers and the order's Sales are told, once for this shipment
            org.mockito.Mockito.verify(paymentDueReports).report(org.mockito.ArgumentMatchers.eq(orderId),
                    any(), org.mockito.ArgumentMatchers.eq(done.shipmentId()), any(),
                    org.mockito.ArgumentMatchers.eq(WAREHOUSE),
                    org.mockito.ArgumentMatchers.argThat(a -> a.compareTo(new BigDecimal("150000")) == 0),
                    org.mockito.ArgumentMatchers.eq("VND"), any(), any());
        }

        @Test
        @DisplayName("a contract order shows its BEFORE_DELIVERY installments still unpaid, not the order's own amount")
        void contractOrder() {
            everythingLabelled();
            orderIs(order(OrderStatus.PICKING, new BigDecimal("1")));
            when(payments.installmentStanding(orderId)).thenReturn(new InstallmentStanding(orderId, true, true,
                    new BigDecimal("70000"), BigDecimal.ZERO, new BigDecimal("200000"), BigDecimal.ZERO, null));

            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);

            assertThat(done.paymentDue().amount()).isEqualByComparingTo("70000");
        }

        @Test
        @DisplayName("nothing owed (zero) is no warning at all; and the completion never blocks on money")
        void nothingOwed() {
            everythingLabelled();
            when(payments.installmentStanding(orderId)).thenReturn(new InstallmentStanding(orderId, true, true,
                    BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("200000"), new BigDecimal("200000"), null));

            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);

            assertThat(done.paymentDue()).isNull();
            assertThat(done.shipmentId()).isNotNull();
            org.mockito.Mockito.verifyNoInteractions(paymentDueReports);
        }
    }

    @Nested
    @DisplayName("completing: replay by request id, a COMPLETED check, and who may complete")
    class Completing {

        private void everythingLabelled() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
        }

        @Test
        @DisplayName("a completion makes one shipment of every labelled carton and marks the order packed")
        void makesOneShipment() {
            everythingLabelled();

            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);

            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            verify(orders).markPacked(orderId, worker);
            verify(shipments).saveAndFlush(any());
            assertThat(check.cartons()).extracting(CartonCheck.Carton::shipmentId).containsOnly(done.shipmentId());
        }

        @Test
        @DisplayName("a request id that already made a shipment for this task answers with it, nothing new")
        void replayByRequestId() {
            everythingLabelled();
            UUID request = UUID.randomUUID();
            ShipmentJpaEntity made = mock(ShipmentJpaEntity.class);
            UUID shipmentId = UUID.randomUUID();
            when(made.getId()).thenReturn(shipmentId);
            when(made.getPackId()).thenReturn(pack.getId());
            when(shipments.findByRequestId(request)).thenReturn(Optional.of(made));

            var done = service.complete(pick.getId(), new PackingCompletion(request, false, null), actor);

            assertThat(done.shipmentId()).isEqualTo(shipmentId);
            verify(shipments, never()).saveAndFlush(any());
            verify(orders, never()).markPacked(any(), any());
        }

        @Test
        @DisplayName("a request id of another task's completion is CONFLICT")
        void requestIdOfAnotherTask() {
            everythingLabelled();
            UUID request = UUID.randomUUID();
            ShipmentJpaEntity elsewhere = mock(ShipmentJpaEntity.class);
            when(elsewhere.getPackId()).thenReturn(UUID.randomUUID());
            when(shipments.findByRequestId(request)).thenReturn(Optional.of(elsewhere));

            assertThat(refusal(() -> service.complete(pick.getId(), new PackingCompletion(request, false, null),
                    actor)).errorCode()).isEqualTo(ErrorCode.CONFLICT);
        }

        @Test
        @DisplayName("a COMPLETED check answers with the last shipment it made, even for a worker who did not start it")
        void completedCheckAnswersAsItIs() {
            everythingLabelled();
            var first = service.complete(pick.getId(), PackingCompletion.whole(), actor);
            ShipmentJpaEntity made = mock(ShipmentJpaEntity.class);
            when(made.getId()).thenReturn(first.shipmentId());
            when(shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())).thenReturn(List.of(made));

            var again = service.complete(pick.getId(), PackingCompletion.whole(), colleague);

            assertThat(again.shipmentId()).isEqualTo(first.shipmentId());
            verify(shipments, org.mockito.Mockito.times(1)).saveAndFlush(any());
        }

        @Test
        @DisplayName("another worker cannot complete an unfinished session: PACKING_TAKEN; a manager can")
        void ownerOrManager() {
            everythingLabelled();

            assertThat(refusal(() -> service.complete(pick.getId(), PackingCompletion.whole(), colleague)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
            assertThat(service.complete(pick.getId(), PackingCompletion.whole(), manager).shipmentId()).isNotNull();
        }

        @Test
        @DisplayName("a partial completion makes the order PARTIALLY_FULFILLED at once (WF4-PF-STATUS) and leaves the "
                + "session IN_PROGRESS")
        void partialCompletion() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            labelAndScan(null);
            service.remove(pick.getId(), "LPN-2", "wet", actor);

            service.complete(pick.getId(), new PackingCompletion(null, true, "one carton wet"), actor);

            verify(orders).markPartlyPacked(orderId, actor.userId());
            verify(orders, never()).markPacked(any(), any());
            verify(orders, never()).recordPacked(any());
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
        }
    }

    @Nested
    @DisplayName("printing the set, and completing without a scan (XUAT3-KT)")
    class PrintingTheSet {

        private final byte[] pdf = {37, 80, 68, 70};

        @BeforeEach
        void theRendererDraws() {
            when(printSetPdf.render(any(), any())).thenReturn(pdf);
        }

        @Test
        @DisplayName("printing issues the labels of cartons that have none, records the set and the version printed on "
                + "each carton, and answers the PDF for the order")
        void printsAndRecords() {
            service.start(pick.getId(), actor);

            var printed = service.printSet(pick.getId(), actor);

            assertThat(printed.orderNumber()).isEqualTo("SO-0001");
            assertThat(printed.pdf()).isEqualTo(pdf);
            assertThat(check.lastPrintSet()).isNotNull();
            assertThat(check.lastPrintSet().cartonCount()).isEqualTo(2);
            assertThat(check.lastPrintSet().printedBy()).isEqualTo(worker);
            assertThat(check.cartons()).allSatisfy(c -> {
                assertThat(c.labelPrinted()).isTrue();
                assertThat(c.status()).as("printing checks nothing").isEqualTo(PackageStatus.TO_CHECK);
            });
            verify(printSetPdf).render(argThat(labels -> labels.size() == 2
                    && labels.get(0).labelBarcode().endsWith("-V1")), argThat(sheet -> sheet.rows().size() == 2
                    && "SO-0001".equals(sheet.orderNumber())));
        }

        @Test
        @DisplayName("an order on hold prints nothing: PACK_ORDER_ON_HOLD, no label issued, no print recorded")
        void heldOrderPrintsNothing() {
            service.start(pick.getId(), actor);
            orderIs(order(OrderStatus.ON_HOLD, BigDecimal.ZERO, com.stockflow.order.api.HoldReason.ADDRESS));

            assertThat(refusal(() -> service.printSet(pick.getId(), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);

            assertThat(check.lastPrintSet()).isNull();
            verify(printSetPdf, never()).render(any(), any());
        }

        @Test
        @DisplayName("a session not started prints nothing: PACK_STATE_CONFLICT")
        void notStarted() {
            assertThat(refusal(() -> service.printSet(pick.getId(), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
            assertThat(check.lastPrintSet()).isNull();
        }

        @Test
        @DisplayName("anyone who works at the station may print it, not only who started the session")
        void noOwnerCheck() {
            service.start(pick.getId(), actor);

            assertThat(service.printSet(pick.getId(), colleague).pdf()).isEqualTo(pdf);
            assertThat(check.lastPrintSet().printedBy()).isEqualTo(otherWorker);
        }

        @Test
        @DisplayName("a drawing that fails fails the call, whatever it recorded first: the exception reaches the "
                + "transaction, which rolls back the print (the class is @Transactional)")
        void drawingFails() {
            service.start(pick.getId(), actor);
            when(printSetPdf.render(any(), any())).thenThrow(new IllegalStateException("font"));

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.printSet(pick.getId(), actor))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(CartonCheckService.class.isAnnotationPresent(
                    org.springframework.transaction.annotation.Transactional.class)).isTrue();
        }

        @Test
        @DisplayName("completing before the set was printed: PACK_PRINT_SET_NOT_PRINTED, nothing changes")
        void completingNeedsTheSet() {
            service.start(pick.getId(), actor);

            assertThat(refusal(() -> service.complete(pick.getId(), PackingCompletion.whole(), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_PRINT_SET_NOT_PRINTED);

            verify(shipments, never()).saveAndFlush(any());
            verify(orders, never()).markPacked(any(), any());
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
        }

        @Test
        @DisplayName("printed, with no scan at all, the check completes: the cartons ship LABELED")
        void completesWithoutAScan() {
            service.start(pick.getId(), actor);
            service.printSet(pick.getId(), actor);

            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);

            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            assertThat(check.cartons()).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.LABELED);
                assertThat(c.checkedBy()).isEqualTo(worker);
                assertThat(c.shipmentId()).isEqualTo(done.shipmentId());
            });
            verify(orders).markPacked(orderId, worker);
        }

        @Test
        @DisplayName("the label download records its print on the cartons; the check is refused for one printed again "
                + "until that print")
        void labelsRecordThePrint() {
            service.start(pick.getId(), actor);
            service.printSet(pick.getId(), actor);
            service.reprint(pick.getId(), "LPN-1", null, null, actor);
            assertThat(service.session(pick.getId(), actor).cartons()).filteredOn(c -> c.lpn().equals("LPN-1"))
                    .singleElement().satisfies(c -> {
                        assertThat(c.needsReprint()).isTrue();
                        assertThat(c.labelVersion()).isEqualTo(2);
                    });
            assertThat(refusal(() -> service.complete(pick.getId(), PackingCompletion.whole(), actor)).errorCode())
                    .isEqualTo(ErrorCode.LABEL_REPRINT_NEEDED);

            var labels = service.labels(pick.getId(), List.of("LPN-1"), colleague);

            assertThat(labels).singleElement().satisfies(l -> assertThat(l.labelVersion()).isEqualTo(2));
            var carton = check.carton("LPN-1").orElseThrow();
            assertThat(carton.labelPrintedVersion()).isEqualTo(2);
            assertThat(carton.labelPrintedBy()).isEqualTo(otherWorker);
            assertThat(service.complete(pick.getId(), PackingCompletion.whole(), actor).shipmentId()).isNotNull();
        }

        @Test
        @DisplayName("printed again after \"Đã kiểm thùng\" (order PACKED): the cartons of the shipment waiting at "
                + "dispatch, at their version, one more print on record; a hold refuses it; after delivery, every carton")
        void printedAgainAfterTheCheck() {
            service.start(pick.getId(), actor);
            service.printSet(pick.getId(), actor);
            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);
            ShipmentJpaEntity row = mock(ShipmentJpaEntity.class);
            when(row.getId()).thenReturn(done.shipmentId());
            when(row.getStatus()).thenReturn(com.stockflow.fulfillment.internal.domain.ShipmentStatus.READY_TO_DISPATCH);
            when(shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())).thenReturn(List.of(row));
            orderIs(order(OrderStatus.PACKED, BigDecimal.ZERO));
            org.mockito.Mockito.clearInvocations(printSetPdf);

            assertThat(service.printSet(pick.getId(), colleague).pdf()).isEqualTo(pdf);

            assertThat(check.printSets()).hasSize(2);
            assertThat(check.lastPrintSet().printedBy()).isEqualTo(otherWorker);
            assertThat(check.cartons()).allSatisfy(c -> assertThat(c.labelVersion()).as("no new version").isEqualTo(1));
            verify(printSetPdf).render(argThat(labels -> labels.size() == 2), any());

            orderIs(order(OrderStatus.ON_HOLD, BigDecimal.ZERO, com.stockflow.order.api.HoldReason.ADDRESS));
            assertThat(refusal(() -> service.printSet(pick.getId(), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);

            // Handed over and delivered: the order left fulfilment, the set still prints (every carton, same version)
            orderIs(order(OrderStatus.DELIVERED, BigDecimal.ZERO));
            when(row.getStatus()).thenReturn(com.stockflow.fulfillment.internal.domain.ShipmentStatus.DELIVERED);
            assertThat(service.printSet(pick.getId(), actor).pdf()).isEqualTo(pdf);
            assertThat(check.printSets()).hasSize(3);
            assertThat(check.cartons()).allSatisfy(c -> assertThat(c.labelVersion()).isEqualTo(1));
        }

        @Test
        @DisplayName("the session lists every print of the set with who printed it, the print that made the set, and "
                + "whether it is out of date")
        void theSessionShowsThePrintHistory() {
            when(identities.displayNames(any())).thenReturn(java.util.Map.of(worker, "Nguyen Van A",
                    otherWorker, "Tran Thi B"));
            service.start(pick.getId(), actor);
            service.printSet(pick.getId(), actor);
            service.printSet(pick.getId(), colleague);

            var session = service.session(pick.getId(), actor);

            assertThat(session.printSetHistory()).containsExactly(new CartonChecks.PrintSet(NOW, "Nguyen Van A", 2),
                    new CartonChecks.PrintSet(NOW, "Tran Thi B", 2));
            assertThat(session.printSetCreated()).isEqualTo(new CartonChecks.PrintSet(NOW, "Nguyen Van A", 2));
            assertThat(session.printSet()).isEqualTo(new CartonChecks.PrintSet(NOW, "Tran Thi B", 2));
            assertThat(session.printSetStale()).isFalse();
        }

        @Test
        @DisplayName("the session says when the set was printed, by whom, how many labels; the carton when its label was")
        void theSessionShowsThePrint() {
            when(identities.displayNames(any())).thenReturn(java.util.Map.of(worker, "Nguyen Van A"));
            var started = service.start(pick.getId(), actor);
            assertThat(started.printSet()).isNull();
            assertThat(started.cartons()).allSatisfy(c -> {
                assertThat(c.labelPrintedAt()).isNull();
                assertThat(c.needsReprint()).as("labelled, never printed").isTrue();
            });

            service.printSet(pick.getId(), actor);
            var session = service.session(pick.getId(), actor);

            assertThat(session.printSet()).isEqualTo(new CartonChecks.PrintSet(NOW, "Nguyen Van A", 2));
            assertThat(session.cartons()).allSatisfy(c -> {
                assertThat(c.labelPrintedAt()).isEqualTo(NOW);
                assertThat(c.needsReprint()).isFalse();
            });
        }
    }

    @Nested
    @DisplayName("removing a damaged carton (08 §4.2 step 4: handled as a shortage)")
    class Removing {

        @Test
        @DisplayName("the carton is REMOVED and its hold no longer stands for the order's delivery batch")
        void theBatchLacksIt() {
            UUID hold = UUID.randomUUID();
            var line = new com.stockflow.fulfillment.internal.entity.PickLineJpaEntity(secondPickLine, pick.getId(),
                    lineId, hold, "SKU-A", "HCM-A-01", null, 2, 10, "LPN-2", true);
            when(pickLines.findById(secondPickLine)).thenReturn(Optional.of(line));
            started();

            service.remove(pick.getId(), "LPN-2", "wet", actor);

            assertThat(check.carton("LPN-2").orElseThrow().status()).isEqualTo(PackageStatus.REMOVED);
            verify(orderReservations).cartonRemoved(orderId, hold);
        }

        @Test
        @DisplayName("WF4-BE3-HOLD: the order is held INVENTORY at the removal, as a short pick report holds it")
        void theOrderIsHeldAtOnce() {
            started();

            service.remove(pick.getId(), "LPN-2", "wet", actor);

            verify(pickLists).holdForRemovedCarton(pick.getId(), secondPickLine, actor);
        }

        @Test
        @DisplayName("WF4-F2C: the order's history is told of the removal - LPN, reason, note - as a partial shipment "
                + "when Sales allowed one already (the fixture order does)")
        void theOrderHistoryIsToldOfTheRemoval() {
            started();

            service.remove(pick.getId(), "LPN-2", "wet", actor);

            verify(cartonRemovals).record(eq(orderId), any(), eq("LPN-2"), eq("DAMAGED"), eq("wet"), eq(true),
                    eq(worker), eq(NOW));
        }

        @Test
        @DisplayName("WF4-F2C: an order without partial shipment says so in the entry - it is held for Sales")
        void theEntrySaysWhenTheOrderIsHeld() {
            started();
            orderIs(orderWithoutPartial());

            service.remove(pick.getId(), "LPN-2", "wet", actor);

            verify(cartonRemovals).record(eq(orderId), any(), eq("LPN-2"), eq("DAMAGED"), eq("wet"), eq(false),
                    eq(worker), eq(NOW));
        }

        @Test
        @DisplayName("a repeated removal writes no second entry")
        void aRepeatedRemovalWritesOneEntry() {
            started();
            service.remove(pick.getId(), "LPN-2", "wet", actor);
            service.remove(pick.getId(), "LPN-2", "wet", actor);

            verify(cartonRemovals, times(1)).record(any(), any(), any(), any(), any(), anyBoolean(), any(), any());
        }

        @Test
        @DisplayName("a repeated removal changes nothing: it does not hold an order whose hold was resolved since")
        void aRepeatedRemovalDoesNotHoldAgain() {
            started();
            service.remove(pick.getId(), "LPN-2", "wet", actor);

            service.remove(pick.getId(), "LPN-2", "wet", actor);

            verify(pickLists, times(1)).holdForRemovedCarton(pick.getId(), secondPickLine, actor);
        }
    }

    @Nested
    @DisplayName("reprinting a label (08 BR-08)")
    class Reprint {

        private void labelled() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            labelAndScan(null);
        }

        @Test
        @DisplayName("while IN_PROGRESS only the worker who started it, or a manager, may")
        void whileWorking() {
            labelled();

            assertThat(refusal(() -> service.reprint(pick.getId(), "LPN-1", null, null, colleague)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", null, null, manager), "LPN-1")).isEqualTo(2);
        }

        @Test
        @DisplayName("on a COMPLETED check too, only the starter or a manager (08 BR-06, review L7): a colleague is "
                + "PACKING_TAKEN and nothing is saved")
        void afterCompletion() {
            labelled();
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
            service.complete(pick.getId(), PackingCompletion.whole(), actor);
            org.mockito.Mockito.clearInvocations(store);

            assertThat(refusal(() -> service.reprint(pick.getId(), "LPN-1", null, null, colleague)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
            verify(store, never()).save(any(), any());
            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", null, null, actor), "LPN-1")).isEqualTo(2);
            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", null, null, manager), "LPN-1")).isEqualTo(3);
        }

        @Test
        @DisplayName("LC-DOIDC: the address changed - every labelled carton gets the next version (reason SPEC_CHANGED), "
                + "and the carton asks for its new label until it is scanned")
        void addressChangeReprintsTheLabels() {
            labelled();

            var reissued = service.reissueLabelsForAddressChange(pick, pack);

            assertThat(reissued).extracting(CartonCheck.Carton::lpn).containsExactlyInAnyOrder("LPN-1", "LPN-2");
            assertThat(check.carton("LPN-1").orElseThrow().labelVersion()).isEqualTo(2);
            assertThat(check.carton("LPN-1").orElseThrow().labelVerified()).as("the new label is to be scanned").isFalse();
            assertThat(check.printsMade()).anyMatch(print -> print.labelVersion() == 2
                    && print.reason() == CartonCheck.ReprintReason.SPEC_CHANGED);
        }

        @Test
        @DisplayName("LC-INALL2: the packing sheet lists the latest label of every carton not removed, and a cancelled "
                + "session reprints nothing")
        void packingSheetListsLatestLabels() {
            labelled();
            service.reprint(pick.getId(), "LPN-1", null, null, actor);

            var sheet = service.labelSheet(pick.getId(), actor);

            assertThat(sheet.rows()).hasSize(2);
            assertThat(sheet.rows().get(0).labelBarcode()).endsWith("-V2");
            pack.cancel();
            assertThat(service.reissueLabelsForAddressChange(pick, pack)).isEmpty();
        }

        @Test
        @DisplayName("a retry with the version the caller saw changes nothing (review L1)")
        void retryWithFromVersion() {
            labelled();

            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", 1, null, actor), "LPN-1")).isEqualTo(2);
            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", 1, null, actor), "LPN-1")).isEqualTo(2);
            assertThat(versionOf(service.reprint(pick.getId(), "LPN-1", 2, null, actor), "LPN-1")).isEqualTo(3);
        }

        @Test
        @DisplayName("labelling every checked carton again after it worked answers the session, not CARTON_NOT_CHECKED "
                + "(review L2), and does not lock the order a second time")
        void labelRetry() {
            labelled();

            var session = service.label(pick.getId(), null, actor);

            assertThat(versionOf(session, "LPN-1")).isEqualTo(1);
            verify(orders, never()).recordFirstLabel(any());
        }

        @Test
        @DisplayName("after completion the corrected carton spec reaches the carton on a reprint while no load plan holds "
                + "it; once a plan does, the reprint keeps the measures its layout used (review M2)")
        void correctedSpecUntilPlanned() {
            labelled();
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
            service.complete(pick.getId(), PackingCompletion.whole(), actor);
            CartonCheck.Carton one = check.carton("LPN-1").orElseThrow();
            check.saved();   // the store wrote the cartons (mocked here)
            when(itemControls.cartonSpecsOfLpns(any())).thenAnswer(everyLpn(new CartonSpec("SKU-A", "CARTON", 10,
                    new BigDecimal("70"), new BigDecimal("40"), new BigDecimal("40"), new BigDecimal("14"), true)));

            service.reprint(pick.getId(), "LPN-1", null, null, actor);
            assertThat(one.lengthCm()).isEqualByComparingTo("70");
            assertThat(one.weightKg()).isEqualByComparingTo("14");

            when(planMembers.findByPackageIdInAndActiveTrue(List.of(one.id()))).thenReturn(List.of(
                    mock(com.stockflow.fulfillment.internal.entity.LoadPlanPackageJpaEntity.class)));
            when(itemControls.cartonSpecsOfLpns(any())).thenAnswer(everyLpn(new CartonSpec("SKU-A", "CARTON", 10,
                    new BigDecimal("80"), new BigDecimal("40"), new BigDecimal("40"), new BigDecimal("15"), true)));
            service.reprint(pick.getId(), "LPN-1", null, null, actor);
            assertThat(one.lengthCm()).as("planned: frozen").isEqualByComparingTo("70");
            assertThat(one.labelVersion()).isEqualTo(3);
        }

        private int versionOf(CartonChecks.Session session, String lpn) {
            return session.cartons().stream().filter(c -> c.lpn().equals(lpn)).findFirst().orElseThrow().labelVersion();
        }

        @Test
        @DisplayName("a check not started has no label; a cancelled one is PACK_STATE_CONFLICT")
        void notStartedOrCancelled() {
            assertThat(refusal(() -> service.reprint(pick.getId(), "LPN-1", null, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
            check.cancel(NOW, java.util.Set.of());
            // the cartons went with the order: a removed carton is named first (LABEL_CARTON_REMOVED), before the state
            assertThat(refusal(() -> service.reprint(pick.getId(), "LPN-1", null, null, actor)).errorCode())
                    .isEqualTo(ErrorCode.LABEL_CARTON_REMOVED);
        }
    }

    @Nested
    @DisplayName("starting and scanning")
    class Starting {

        @Test
        @DisplayName("a task still being picked or staged is PACKING_NOT_READY")
        void notReady() {
            PickJpaEntity staged = new PickJpaEntity(pick.getId(), orderId, "SO-0001", WAREHOUSE,
                    PickStatus.STAGED);
            when(picks.lockById(pick.getId())).thenReturn(Optional.of(staged));

            assertThat(refusal(() -> service.start(pick.getId(), actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_NOT_READY);
        }

        @Test
        @DisplayName("reassign (08 BR-12): a manager hands the session to an assignable worker, who then holds it")
        void reassignHandsTheSessionOver() {
            service.start(pick.getId(), actor);
            when(identities.assignableUsers(any(), any())).thenReturn(List.of(
                    new com.stockflow.identity.api.AssignableUser(otherWorker, "Dat", List.of("WAREHOUSE_STAFF"))));

            var session = service.reassign(pick.getId(), otherWorker, assigner);

            assertThat(session.startedBy()).isEqualTo(otherWorker);
            assertThat(session.status()).isEqualTo("IN_PROGRESS");
            assertThat(service.check(pick.getId(), "LPN-1", colleague).cartons())
                    .extracting(CartonChecks.Carton::status).contains("CHECKED");
            assertThat(refusal(() -> service.check(pick.getId(), "LPN-2", actor)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
        }

        @Test
        @DisplayName("reassign needs the permission, an assignable target and a session in progress")
        void reassignRefusals() {
            when(identities.assignableUsers(any(), any())).thenReturn(List.of(
                    new com.stockflow.identity.api.AssignableUser(otherWorker, "Dat", List.of("WAREHOUSE_STAFF"))));
            // Not started yet: nothing to hand over
            assertThat(refusal(() -> service.reassign(pick.getId(), otherWorker, assigner)).errorCode())
                    .isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
            service.start(pick.getId(), actor);

            assertThat(refusal(() -> service.reassign(pick.getId(), otherWorker, manager)).errorCode())
                    .isEqualTo(ErrorCode.FORBIDDEN);
            var notAssignable = refusal(() -> service.reassign(pick.getId(), UUID.randomUUID(), assigner));
            assertThat(notAssignable.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(notAssignable.fieldErrors()).singleElement()
                    .satisfies(error -> assertThat(error.field()).isEqualTo("assignedUserId"));
            assertThat(refusal(() -> service.reassign(pick.getId(), null, assigner)).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
            // The one who holds it already
            when(identities.assignableUsers(any(), any())).thenReturn(List.of(
                    new com.stockflow.identity.api.AssignableUser(worker, "A", List.of("WAREHOUSE_STAFF"))));
            assertThat(refusal(() -> service.reassign(pick.getId(), worker, assigner)).errorCode())
                    .isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("starting receives the picked cartons as TO_CHECK; a second worker is PACKING_TAKEN")
        void startReceivesCartons() {
            var session = service.start(pick.getId(), actor);

            assertThat(session.status()).isEqualTo("IN_PROGRESS");
            assertThat(session.cartons()).extracting(CartonChecks.Carton::status).containsOnly("TO_CHECK");
            assertThat(refusal(() -> service.start(pick.getId(), colleague)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
        }

        @Test
        @DisplayName("scanning a carton of another order's task is CARTON_NOT_IN_TASK and saves nothing new")
        void foreignCarton() {
            started();

            assertThat(refusal(() -> service.check(pick.getId(), "LPN-OF-ANOTHER-ORDER", actor)).errorCode())
                    .isEqualTo(ErrorCode.CARTON_NOT_IN_TASK);
            // WF4-LPN-FOREIGN: besides the refusal, the warehouse manager is told (through the reporter).
            org.mockito.Mockito.verify(foreignCartons).report(pick, "LPN-OF-ANOTHER-ORDER", actor.userId(), NOW);
        }

        @Test
        @DisplayName("a carton of the task, or another refusal, reports nothing to the manager")
        void ownCartonReportsNothing() {
            started();

            service.check(pick.getId(), "LPN-1", actor);

            org.mockito.Mockito.verifyNoInteractions(foreignCartons);
        }

        @Test
        @DisplayName("the session lists the SKUs whose carton spec has no size, so the screen can say why labelling stops")
        void sessionNamesUnmeasuredSkus() {
            when(itemControls.cartonSpecsOfLpns(any())).thenAnswer(everyLpn(new CartonSpec("SKU-A", "CARTON", 10, null,
                    null, null, null, true)));

            var session = service.start(pick.getId(), actor);

            assertThat(session.skusWithoutCartonSpec()).containsExactly("SKU-A");
        }
    }

    @Nested
    @DisplayName("starting issues the shipping labels (owner decision LC-MOBPHAT-0212)")
    class LabelsAtStart {

        private List<String> barcodes(CartonChecks.Session session) {
            return session.cartons().stream().map(CartonChecks.Carton::labelBarcode).toList();
        }

        @Test
        @DisplayName("start gives every carton its version 1 label, with the carton spec's measures and one print "
                + "each; no carton changes status and nothing is left to print")
        void startIssuesVersionOneLabels() {
            var session = service.start(pick.getId(), actor);

            assertThat(session.status()).isEqualTo("IN_PROGRESS");
            assertThat(session.cartons()).hasSize(2).allSatisfy(c -> {
                assertThat(c.labelVersion()).isEqualTo(1);
                assertThat(c.labelBarcode()).isEqualTo("SO-0001-C" + c.packageNo() + "-V1");
                assertThat(c.status()).isEqualTo("TO_CHECK");
                assertThat(c.lengthCm()).isNotNull();
                assertThat(c.weightKg()).isNotNull();
            });
            assertThat(session.labelsToPrint()).isZero();
            assertThat(session.skusWithoutCartonSpec()).isEmpty();
            assertThat(check.printsMade()).hasSize(2)
                    .allSatisfy(print -> assertThat(print.labelVersion()).isEqualTo(1));
            verify(orders, never()).recordFirstLabel(any());
        }

        @Test
        @DisplayName("a second start - a retry, or the manager - changes nothing: same codes, no new print")
        void secondStartChangesNothing() {
            var first = service.start(pick.getId(), actor);
            var again = service.start(pick.getId(), actor);
            var byManager = service.start(pick.getId(), manager);

            assertThat(barcodes(again)).containsExactlyElementsOf(barcodes(first));
            assertThat(byManager.cartons()).extracting(CartonChecks.Carton::labelVersion).containsOnly(1);
            assertThat(check.printsMade()).hasSize(2);
        }

        @Test
        @DisplayName("carton-labels after the start answers the session as it is: nothing issued, nothing printed again")
        void labelAfterStartIsANoOp() {
            var started = service.start(pick.getId(), actor);

            var labelled = service.label(pick.getId(), null, actor);
            var named = service.label(pick.getId(), List.of("LPN-1"), actor);

            assertThat(barcodes(labelled)).containsExactlyElementsOf(barcodes(started));
            assertThat(barcodes(named)).containsExactlyElementsOf(barcodes(started));
            assertThat(check.printsMade()).hasSize(2);
        }

        @Test
        @DisplayName("the mobile flow - start, scan the LPN, scan the label - never calls label and reaches LABELED")
        void mobileFlowNeedsNoLabelCall() {
            var started = service.start(pick.getId(), actor);
            service.check(pick.getId(), "LPN-1", actor);

            var session = service.scanLabel(pick.getId(), "LPN-1", started.cartons().get(0).labelBarcode(), actor);

            assertThat(session.cartons().stream().filter(c -> c.lpn().equals("LPN-1")).findFirst().orElseThrow()
                    .status()).isEqualTo("LABELED");
            assertThat(check.printsMade()).hasSize(2);
        }

        @Test
        @DisplayName("a COMPLETED session answers as it is: starting issues nothing")
        void completedSessionIssuesNothing() {
            service.start(pick.getId(), actor);
            service.printSet(pick.getId(), actor);
            service.complete(pick.getId(), PackingCompletion.whole(), actor);

            var session = service.start(pick.getId(), actor);

            assertThat(session.status()).isEqualTo("COMPLETED");
            assertThat(check.printsMade()).hasSize(2);
        }

        @Test
        @DisplayName("an order on hold starts without labels (08 §6: 'chờ Sale gỡ rồi in nhãn'); after the hold "
                + "the next start issues them")
        void heldOrderStartsWithoutLabels() {
            orderIs(order(OrderStatus.ON_HOLD, BigDecimal.ZERO, com.stockflow.order.api.HoldReason.ADDRESS));

            var session = service.start(pick.getId(), actor);

            assertThat(session.status()).isEqualTo("IN_PROGRESS");
            assertThat(session.holdReason()).isEqualTo("ADDRESS");
            assertThat(session.cartons()).extracting(CartonChecks.Carton::labelVersion).containsOnly(0);
            assertThat(session.labelsToPrint()).isEqualTo(2);
            assertThat(check.printsMade()).isEmpty();

            orderIs(order(OrderStatus.PICKING, BigDecimal.ZERO));
            var resumed = service.start(pick.getId(), actor);

            assertThat(resumed.cartons()).extracting(CartonChecks.Carton::labelVersion).containsOnly(1);
        }

        @Test
        @DisplayName("a task started by someone else is still PACKING_TAKEN and issues nothing more")
        void anotherWorkerIssuesNothing() {
            service.start(pick.getId(), actor);

            assertThat(refusal(() -> service.start(pick.getId(), colleague)).errorCode())
                    .isEqualTo(ErrorCode.PACKING_TAKEN);
            assertThat(check.printsMade()).hasSize(2);
        }
    }

    @Nested
    @DisplayName("a held order at the station (WF4-K2, owner decision P5): only label and complete are refused")
    class HeldOrder {

        private void held(com.stockflow.order.api.HoldReason reason) {
            orderIs(order(OrderStatus.ON_HOLD, BigDecimal.ZERO, reason));
        }

        @Test
        @DisplayName("start and scan still work, whatever the hold reason; the session names the reason")
        void startAndScanWork() {
            for (var reason : List.of(com.stockflow.order.api.HoldReason.ADDRESS,
                    com.stockflow.order.api.HoldReason.PAYMENT, com.stockflow.order.api.HoldReason.INVENTORY)) {
                held(reason);
                var session = service.start(pick.getId(), actor);
                assertThat(session.holdReason()).isEqualTo(reason.name());
                assertThat(service.check(pick.getId(), "LPN-1", actor).holdReason()).isEqualTo(reason.name());
            }
        }

        @Test
        @DisplayName("an order that is not held has no hold reason in its session")
        void noReasonWhenNotHeld() {
            assertThat(service.start(pick.getId(), actor).holdReason()).isNull();
        }

        @Test
        @DisplayName("label is PACK_ORDER_ON_HOLD with the hold reason in the details; nothing is labelled or locked")
        void labelIsRefused() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            held(com.stockflow.order.api.HoldReason.ADDRESS);

            var refused = refusal(() -> service.label(pick.getId(), null, actor));

            assertThat(refused.errorCode()).isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);
            assertThat(refused.details()).containsEntry("holdReason", "ADDRESS");
            assertThat(check.carton("LPN-1").orElseThrow().status()).isEqualTo(PackageStatus.CHECKED);
            verify(orders, never()).recordFirstLabel(any());
        }

        @Test
        @DisplayName("complete is PACK_ORDER_ON_HOLD too, with the hold reason")
        void completeIsRefused() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            held(com.stockflow.order.api.HoldReason.PAYMENT);

            var refused = refusal(() -> service.complete(pick.getId(), PackingCompletion.whole(), actor));

            assertThat(refused.errorCode()).isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);
            assertThat(refused.details()).containsEntry("holdReason", "PAYMENT");
            verify(orders, never()).markPacked(any(), any());
        }

        @Test
        @DisplayName("view, reprint and removing a damaged carton still work on a held order")
        void otherOperationsStayOpen() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            labelAndScan(List.of("LPN-1"));
            held(com.stockflow.order.api.HoldReason.CUSTOMER);

            assertThat(service.session(pick.getId(), actor).holdReason()).isEqualTo("CUSTOMER");
            assertThat(service.reprint(pick.getId(), "LPN-1", null, null, actor).cartons()).isNotEmpty();
            service.remove(pick.getId(), "LPN-2", "wet", actor);
            assertThat(check.carton("LPN-2").orElseThrow().status()).isEqualTo(PackageStatus.REMOVED);
        }

        @Test
        @DisplayName("RTM-RTDCANCEL: the check reopened for replacement cartons of a cancelled shipment carries no hold "
                + "reason (the station must not block) and labels although the order waits on the shortage hold")
        void replacementCheckHasNoBlockingReason() {
            ShipmentJpaEntity cancelled = mock(ShipmentJpaEntity.class);
            when(cancelled.getPackId()).thenReturn(pack.getId());
            when(cancelled.getStatus()).thenReturn(com.stockflow.fulfillment.internal.domain.ShipmentStatus.CANCELLED);
            when(packs.findByPickIdIn(any())).thenReturn(List.of(pack));
            when(shipments.findByPackIdIn(any())).thenReturn(List.of(cancelled));
            held(com.stockflow.order.api.HoldReason.INVENTORY);

            assertThat(service.start(pick.getId(), actor).holdReason()).isNull();
            assertThat(service.check(pick.getId(), "LPN-1", actor).holdReason()).isNull();
            labelAndScan(null);

            assertThat(check.carton("LPN-1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
        }

        @Test
        @DisplayName("once Sales resolves the hold the same session labels again")
        void labelsAfterTheHoldIsResolved() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            held(com.stockflow.order.api.HoldReason.ADDRESS);
            refusal(() -> service.label(pick.getId(), null, actor));
            orderIs(order(OrderStatus.PICKING, BigDecimal.ZERO));

            labelAndScan(null);

            assertThat(check.carton("LPN-1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
        }
    }

    @Nested
    @DisplayName("the order was cancelled (08 BR-04): cancelForOrder")
    class Cancelling {

        private ShipmentJpaEntity shipment(UUID id, com.stockflow.fulfillment.internal.domain.ShipmentStatus status) {
            ShipmentJpaEntity row = mock(ShipmentJpaEntity.class);
            com.stockflow.fulfillment.internal.domain.Shipment domain =
                    mock(com.stockflow.fulfillment.internal.domain.Shipment.class);
            when(domain.status()).thenReturn(status);
            when(row.toDomain()).thenReturn(domain);
            when(row.getId()).thenReturn(id);
            when(row.getStatus()).thenReturn(status);
            return row;
        }

        /** A shipment of the session waiting for dispatch, as a row the service can cancel for real. */
        private ShipmentJpaEntity waiting(UUID id) {
            return ShipmentJpaEntity.of(com.stockflow.fulfillment.internal.domain.Shipment.ready(id, "SO-1-S1", orderId,
                    pack.getId(), WAREHOUSE, UUID.randomUUID(), 1, null, UUID.randomUUID(), NOW));
        }

        @Test
        @DisplayName("4C-7: the order's shipments waiting for dispatch are cancelled here - out of their load plan and "
                + "off the vehicle, timeline written - and their cartons removed with them")
        void cancelsTheShipmentsWaitingForDispatch() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);
            ShipmentJpaEntity waiting = waiting(done.shipmentId());
            when(shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())).thenReturn(List.of(waiting));
            when(planVehicles.partlyGone(done.shipmentId())).thenReturn(false);

            service.cancelForOrder(pick, pack);

            verify(loadPlans).releaseShipment(done.shipmentId(), NOW);
            verify(planVehicles).withdraw(done.shipmentId(), NOW);
            assertThat(waiting.getStatus()).isEqualTo(com.stockflow.fulfillment.internal.domain.ShipmentStatus.CANCELLED);
            verify(shipments).save(waiting);
            verify(timeline).record(any(), eq(com.stockflow.fulfillment.internal.domain.ShipmentStatus.READY_TO_DISPATCH),
                    any(), eq(pick.getOrderNumber()), any());
            assertThat(check.carton("LPN-1").orElseThrow().status())
                    .isEqualTo(com.stockflow.fulfillment.internal.domain.PackageStatus.REMOVED);
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
        }

        @Test
        @DisplayName("a shipment a load plan's vehicle already left with in part is not cancelled (goods are with the "
                + "carrier): left for a person to resolve, its cartons stay")
        void leavesAShipmentThatLeftInPart() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);
            ShipmentJpaEntity gone = waiting(done.shipmentId());
            when(shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())).thenReturn(List.of(gone));
            when(planVehicles.partlyGone(done.shipmentId())).thenReturn(true);

            service.cancelForOrder(pick, pack);

            verify(loadPlans, never()).releaseShipment(any(), any());
            verify(shipments, never()).save(gone);
            assertThat(gone.getStatus()).isEqualTo(com.stockflow.fulfillment.internal.domain.ShipmentStatus.READY_TO_DISPATCH);
            assertThat(check.carton("LPN-1").orElseThrow().status())
                    .isEqualTo(com.stockflow.fulfillment.internal.domain.PackageStatus.LABELED);
        }

        @Test
        @DisplayName("it reads the session's CANCELLED shipments and removes their cartons with the unshipped ones; a carton of "
                + "a shipment that did not cancel stays")
        void removesCartonsOfCancelledShipments() {
            started();
            service.check(pick.getId(), "LPN-1", actor);
            service.check(pick.getId(), "LPN-2", actor);
            labelAndScan(null);
            var done = service.complete(pick.getId(), PackingCompletion.whole(), actor);
            UUID kept = UUID.randomUUID();
            // LPN-2 sits in another shipment, which did not cancel (it left on a vehicle)
            var keptCarton = check.carton("LPN-2").orElseThrow();
            check.ship(new CartonCheck.Completion(List.of(keptCarton), true, List.of()), kept, worker, NOW);
            var cancelled = shipment(done.shipmentId(), com.stockflow.fulfillment.internal.domain.ShipmentStatus.CANCELLED);
            var left = shipment(kept, com.stockflow.fulfillment.internal.domain.ShipmentStatus.HANDED_OVER);
            when(shipments.findByPackIdOrderByReadyAtAscIdAsc(pack.getId())).thenReturn(List.of(cancelled, left));

            service.cancelForOrder(pick, pack);

            var one = check.carton("LPN-1").orElseThrow();
            assertThat(one.status()).isEqualTo(com.stockflow.fulfillment.internal.domain.PackageStatus.REMOVED);
            assertThat(one.shipmentId()).isNull();
            assertThat(keptCarton.status()).isEqualTo(com.stockflow.fulfillment.internal.domain.PackageStatus.LABELED);
            assertThat(keptCarton.shipmentId()).isEqualTo(kept);
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
            verify(store, org.mockito.Mockito.atLeastOnce()).save(check, pack);
        }

        @Test
        @DisplayName("with no shipment at all, every carton is removed and the session cancelled")
        void noShipments() {
            started();
            service.check(pick.getId(), "LPN-1", actor);

            service.cancelForOrder(pick, pack);

            assertThat(check.cartons()).allSatisfy(c -> assertThat(c.status())
                    .isEqualTo(com.stockflow.fulfillment.internal.domain.PackageStatus.REMOVED));
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
        }
    }
}
