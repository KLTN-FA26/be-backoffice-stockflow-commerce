package com.stockflow.order.internal.service;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.OrderConfirmed;
import com.stockflow.customer.api.Responsible;
import com.stockflow.customer.api.ResponsibleKind;
import com.stockflow.customer.api.ResponsibleSales;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.internal.domain.ContractCreditReviews;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderEvent;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesFollowUps;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.common.domain.Money;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.WAREHOUSE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Flow audit 2026-12-03: the three hand-offs that broke - Sales told at once when an order is confirmed (L4), the
 * Production Coordinator told of a batch short with no production order (L5), the warehouse told of a batch held in full
 * (L7) - and whether the warehouse may release now (L2 / L7), the flag the order page gates "Xuất kho" on.
 */
class FlowAuditHandOffTest {

    // ---- L4: OrderConfirmed on every route to CONFIRMED -------------------------------------------------------------

    @Nested
    @DisplayName("L4: OrderConfirmed is registered on each route to CONFIRMED, and on no other")
    class Confirmed {

        private Order draft() {
            Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 1), UUID.randomUUID(),
                    UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            order.sendContract(STAFF, NOW);
            order.pullDomainEvents();
            return order;
        }

        private List<OrderConfirmed> confirmations(Order order) {
            return order.pullDomainEvents().stream().filter(OrderEvent.Confirmed.class::isInstance)
                    .map(e -> ((OrderEvent.Confirmed) e).payload()).toList();
        }

        @Test
        @DisplayName("signed with nothing due on signing: confirmed at once, route CONTRACT_SIGNED")
        void signedWithNothingDue() {
            Order order = draft();
            order.contractSigned(false, false, STAFF, NOW);

            assertThat(order.status()).isEqualTo(OrderStatus.CONFIRMED);
            assertThat(confirmations(order)).singleElement().satisfies(event -> {
                assertThat(event.orderId()).isEqualTo(order.id().value());
                assertThat(event.orderNumber()).isEqualTo(order.orderNumber().value());
                assertThat(event.customerId()).isEqualTo(order.customerId());
                assertThat(event.route()).isEqualTo("CONTRACT_SIGNED");
                assertThat(event.confirmedAt()).isEqualTo(NOW);
            });
        }

        @Test
        @DisplayName("a deposit due on signing: nothing at signing, then INSTALLMENT_PAID once it is paid - and never "
                + "again for a second call")
        void paidOnSigning() {
            Order order = draft();
            order.contractSigned(false, true, STAFF, NOW);
            assertThat(order.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(confirmations(order)).isEmpty();

            assertThat(order.confirmByInstallments(NOW)).isTrue();
            assertThat(confirmations(order)).singleElement()
                    .satisfies(event -> assertThat(event.route()).isEqualTo("INSTALLMENT_PAID"));
            assertThat(order.confirmByInstallments(NOW)).isFalse();
            assertThat(confirmations(order)).isEmpty();
        }

        @Test
        @DisplayName("held for credit: nothing at signing; approved with nothing due on signing, CREDIT_APPROVED; "
                + "approved with a deposit still due, nothing (it waits PENDING_PAYMENT)")
        void creditApproved() {
            Order approved = draft();
            approved.contractSigned(true, false, STAFF, NOW);
            assertThat(confirmations(approved)).isEmpty();
            approved.approveCredit(STAFF, NOW, false);
            assertThat(confirmations(approved)).singleElement()
                    .satisfies(event -> assertThat(event.route()).isEqualTo("CREDIT_APPROVED"));

            Order waiting = draft();
            waiting.contractSigned(true, true, STAFF, NOW);
            waiting.pullDomainEvents();
            waiting.approveCredit(STAFF, NOW, true);
            assertThat(waiting.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(confirmations(waiting)).isEmpty();
        }
    }

    // ---- L4 / L6: the Sales notices ---------------------------------------------------------------------------------

    @Nested
    @DisplayName("L4 / L6: told at once, once per order - L4 the coordinators, L6 Sales")
    class SalesNotices {

        private final Inbox inbox = mock(Inbox.class);
        private final ResponsibleSales responsible = mock(ResponsibleSales.class);
        private final UUID owner = UUID.randomUUID();
        private final UUID customer = UUID.randomUUID();
        private final UUID coordinator = UUID.randomUUID();
        private final IdentityService identity = mock(IdentityService.class);
        private final SalesFollowUpService followUps = new SalesFollowUpService(mock(SalesFollowUps.class), inbox,
                new SalesRecipients(responsible, Clock.fixed(NOW, ZoneOffset.UTC)), identity,
                mock(PaymentService.class), Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofDays(3), Duration.ofDays(3),
                mock(ContractCreditReviews.class), Duration.ofHours(24), new ContractProperties(2, 5, 6, 8));

        @BeforeEach
        void anOwner() {
            when(responsible.responsibleFor(anyCollection(), any())).thenAnswer(call -> {
                Collection<?> ids = call.getArgument(0);
                return ids.contains(customer) ? Map.of(customer, new Responsible(customer, ResponsibleKind.OWNER, owner,
                        owner, List.of())) : Map.of();
            });
            when(inbox.post(any(), any())).thenReturn(1);
            when(identity.notificationRecipientsHolding("sales-order-shipping-warehouses:UPDATE", null))
                    .thenReturn(List.of(new com.stockflow.identity.api.StaffContact(coordinator, "dp@x.vn")));
        }

        @Test
        @DisplayName("confirmed without a warehouse: whoever chooses it (the coordinators, owner 21/12) is told, not the "
                + "Sales owner, keyed confirmed:<order> - the hourly run's own key, so the two never tell twice")
        void confirmedTellsTheCoordinatorsOnce() {
            UUID orderId = UUID.randomUUID();

            assertThat(followUps.orderConfirmed(orderId, "SO-20261203-000001", customer, false)).isEqualTo(1);

            ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
            verify(inbox).post(eq(List.of(coordinator)), told.capture());
            assertThat(told.getValue().category()).isEqualTo("ORDER_FLOW");
            assertThat(told.getValue().dedupeKey()).isEqualTo("confirmed:" + orderId);
            assertThat(told.getValue().title()).isEqualTo("Đơn SO-20261203-000001 đã xác nhận — chọn kho xuất");
            assertThat(told.getValue().link()).isEqualTo("/admin/orders/" + orderId);
        }

        @Test
        @DisplayName("confirmed without a warehouse and nobody may choose it: nobody is told - Sales are not the fallback")
        void confirmedWithNoCoordinatorTellsNobody() {
            when(identity.notificationRecipientsHolding("sales-order-shipping-warehouses:UPDATE", null))
                    .thenReturn(List.of());
            assertThat(followUps.orderConfirmed(UUID.randomUUID(), "SO-1", customer, false)).isZero();
            verify(inbox, never()).post(any(), any());
        }

        @Test
        @DisplayName("an order whose warehouse is chosen already is told nothing")
        void warehouseChosenTellsNobody() {
            assertThat(followUps.orderConfirmed(UUID.randomUUID(), "SO-1", customer, true)).isZero();
            verify(inbox, never()).post(any(), any());
        }

        @Test
        @DisplayName("the listener reads the warehouse now: chosen meanwhile, nothing; still none, the coordinators are told")
        void listenerReadsTheWarehouse() {
            OrderRepository orders = mock(OrderRepository.class);
            Order placed = OrderFixtures.confirmed();
            when(orders.findById(placed.id())).thenReturn(Optional.of(placed));
            new OrderConfirmedNotices(orders, followUps, mock(QuotedShippingWarehouse.class))
                    .on(new OrderConfirmed(placed.id().value(), "SO-1", customer,
                    "CONTRACT_SIGNED", NOW));
            verify(inbox, never()).post(any(), any());

            Order unplaced = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 2), customer, UUID.randomUUID(),
                    List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            unplaced.sendContract(STAFF, NOW);
            unplaced.contractSigned(false, false, STAFF, NOW);
            when(orders.findById(unplaced.id())).thenReturn(Optional.of(unplaced));
            new OrderConfirmedNotices(orders, followUps, mock(QuotedShippingWarehouse.class))
                    .on(new OrderConfirmed(unplaced.id().value(), "SO-2", customer,
                    "CONTRACT_SIGNED", NOW));
            verify(inbox, times(1)).post(eq(List.of(coordinator)), any());
        }

        @Test
        @DisplayName("owner decision 2026-12-06: placed at its quote's warehouse, nobody is told; the choice refused or "
                + "failing, the coordinators are told and the listener does not fail")
        void quotedWarehouseFirstThenTheNotice() {
            OrderRepository orders = mock(OrderRepository.class);
            QuotedShippingWarehouse quoted = mock(QuotedShippingWarehouse.class);
            Order unplaced = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 6), 3), customer, UUID.randomUUID(),
                    List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            unplaced.sendContract(STAFF, NOW);
            unplaced.contractSigned(false, false, STAFF, NOW);
            when(orders.findById(unplaced.id())).thenReturn(Optional.of(unplaced));
            OrderConfirmed confirmed = new OrderConfirmed(unplaced.id().value(), "SO-3", customer, "CONTRACT_SIGNED",
                    NOW);

            when(quoted.chooseForConfirmed(unplaced.id().value())).thenReturn(true);
            new OrderConfirmedNotices(orders, followUps, quoted).on(confirmed);
            verify(inbox, never()).post(any(), any());
            verify(orders, never()).findById(any());

            org.mockito.Mockito.doThrow(new com.stockflow.common.error.BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND,
                    "closed")).when(quoted).chooseForConfirmed(unplaced.id().value());
            new OrderConfirmedNotices(orders, followUps, quoted).on(confirmed);
            verify(inbox, times(1)).post(eq(List.of(coordinator)), any());

            org.mockito.Mockito.doThrow(new IllegalStateException("db down")).when(quoted)
                    .chooseForConfirmed(unplaced.id().value());
            new OrderConfirmedNotices(orders, followUps, quoted).on(confirmed);
            verify(inbox, times(2)).post(eq(List.of(coordinator)), any());
        }

        @Test
        @DisplayName("L6: production waits for the warehouse - the owner is told, keyed once per order")
        void productionAwaitsWarehouse() {
            UUID orderId = UUID.randomUUID();

            followUps.productionAwaitsWarehouse(orderId, "SO-20261203-000002", customer);

            ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
            verify(inbox).post(eq(List.of(owner)), told.capture());
            assertThat(told.getValue().dedupeKey()).isEqualTo("production-awaits-warehouse:" + orderId);
            assertThat(told.getValue().title()).contains("SO-20261203-000002").contains("chọn kho xuất");
            assertThat(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE.httpStatus()).isEqualTo(409);
        }
    }

    // ---- L2 / L7: release readiness ---------------------------------------------------------------------------------

    @Nested
    @DisplayName("L2 / L7: releaseReadiness answers the release's checks without throwing")
    class Readiness {

        private final OrderRepository repository = mock(OrderRepository.class);
        private final ShippingWarehouseService shippingWarehouses = mock(ShippingWarehouseService.class);
        private final DeliveryBatchService batches = mock(DeliveryBatchService.class);
        private final DeliveryFailureCases failures = mock(DeliveryFailureCases.class);
        private final OrderReleaseService service = new OrderReleaseService(repository, mock(WarehouseDirectory.class),
                mock(OrderEventPublisher.class), mock(OrderService.class), Clock.fixed(NOW, ZoneOffset.UTC),
                mock(PaymentService.class), mock(OrderStockAllocation.class), shippingWarehouses, batches,
                mock(DeliveryBatchRecords.class), failures);
        private final UUID batchId = UUID.randomUUID();

        /** A confirmed order of one delivery batch of 20 cartons, of which {@code held} are held. */
        private Order scheduled(int held) {
            Order order = OrderFixtures.confirmed();
            UUID line = order.lines().getFirst().id();
            DeliveryBatch batch = new DeliveryBatch(batchId, 1, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 12),
                    List.of(new DeliveryBatch.Line(UUID.randomUUID(), line, 20)));
            when(repository.findById(order.id())).thenReturn(Optional.of(order));
            when(failures.ofOrder(order.id().value())).thenReturn(List.of());
            when(batches.scheduled(order)).thenReturn(true);
            when(batches.nextUnreleased(order)).thenReturn(Optional.of(batch));
            when(batches.releasableNow(order)).thenReturn(OptionalInt.of(1));
            when(shippingWarehouses.coverage(order.id().value())).thenReturn(new ShippingWarehouseService.Coverage(
                    order.id().value(), WAREHOUSE, "HCM", "Kho HCM", held >= 20,
                    List.of(new ShippingWarehouseService.LineCoverage(line, "CUP-12OZ", 20, held, 20 - held)),
                    List.of(new ShippingWarehouseService.BatchCoverage(1, batch.windowStart(), batch.windowEnd(),
                            held >= 20, List.of(new ShippingWarehouseService.LineCoverage(line, "CUP-12OZ", 20, held,
                            20 - held))))));
            return order;
        }

        @Test
        @DisplayName("0/20 held: not releasable, ORDER_STOCK_NOT_HELD, the batch and its 0 of 20 named")
        void nothingHeld() {
            Order order = scheduled(0);

            OrderReleases.ReleaseReadiness readiness = service.readiness(order.id().value());

            assertThat(readiness.releasable()).isFalse();
            assertThat(readiness.reason()).isEqualTo("ORDER_STOCK_NOT_HELD");
            assertThat(readiness.kind()).isEqualTo("BATCH");
            assertThat(readiness.deliveryBatchId()).isEqualTo(batchId);
            assertThat(readiness.batchSeq()).isEqualTo(1);
            assertThat(readiness.neededCartons()).isEqualTo(20);
            assertThat(readiness.heldCartons()).isZero();
            assertThat(readiness.warehouseId()).isEqualTo(WAREHOUSE);
        }

        @Test
        @DisplayName("20/20 held: releasable, no reason")
        void allHeld() {
            Order order = scheduled(20);

            OrderReleases.ReleaseReadiness readiness = service.readiness(order.id().value());

            assertThat(readiness.releasable()).isTrue();
            assertThat(readiness.reason()).isNull();
            assertThat(readiness.neededCartons()).isEqualTo(20);
            assertThat(readiness.heldCartons()).isEqualTo(20);
        }

        @Test
        @DisplayName("the batch before still on its way: DELIVERY_BATCH_NOT_NEXT, whatever is held")
        void notNext() {
            Order order = scheduled(20);
            when(batches.releasableNow(order)).thenReturn(OptionalInt.empty());

            assertThat(service.readiness(order.id().value()).reason()).isEqualTo("DELIVERY_BATCH_NOT_NEXT");
        }

        @Test
        @DisplayName("before the warehouse is chosen, while unpaid, or on hold: the view's own reasons")
        void notYet() {
            Order unplaced = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 3), UUID.randomUUID(),
                    UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            unplaced.sendContract(STAFF, NOW);
            unplaced.contractSigned(false, false, STAFF, NOW);
            when(repository.findById(unplaced.id())).thenReturn(Optional.of(unplaced));
            assertThat(service.readiness(unplaced.id().value()).reason()).isEqualTo("NO_SHIPPING_WAREHOUSE");

            Order unpaid = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 4), UUID.randomUUID(),
                    UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            unpaid.sendContract(STAFF, NOW);
            unpaid.contractSigned(false, true, STAFF, NOW);
            when(repository.findById(unpaid.id())).thenReturn(Optional.of(unpaid));
            assertThat(service.readiness(unpaid.id().value()).reason()).isEqualTo("ORDER_NOT_CONFIRMED");

            Order held = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 5), UUID.randomUUID(),
                    UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            held.sendContract(STAFF, NOW);
            held.contractSigned(true, false, STAFF, NOW);
            when(repository.findById(held.id())).thenReturn(Optional.of(held));
            assertThat(service.readiness(held.id().value()).reason()).isEqualTo("ORDER_ON_HOLD");
            verify(shippingWarehouses, never()).coverage(any());
        }

        /**
         * P7c (owner 12/12/2026, 17 BR-42, GT-9): a failed delivery no longer holds the order - its case alone holds
         * later batches back. Only the lids (S2) handed over, failed and reported back, their receipt pending; the cups
         * are still to ship, so the order is PARTIALLY_FULFILLED, not on hold, with a return waiting for Sales.
         */
        private Order returnWaitingForSales() {
            UUID s2 = UUID.randomUUID();
            Order order = OrderFixtures.released();
            order.decidePartialShipment(true);
            order.startPicking(STAFF, NOW);
            order.recordHandover(new com.stockflow.order.api.ShipmentHandover(s2, List.of(
                    new com.stockflow.order.api.ShipmentHandover.Line(order.lines().get(1).id(), 5)), NOW, STAFF));
            order.recordShipmentDeliveryFailed(s2, com.stockflow.order.api.DeliveryFailureReason.CUSTOMER_ABSENT, null,
                    NOW, STAFF);
            assertThat(order.holdForFailedDelivery(NOW, STAFF)).as("P7c: never a hold").isEmpty();
            order.recordShipmentReturned(s2, NOW, STAFF);
            when(repository.findById(order.id())).thenReturn(Optional.of(order));
            when(failures.ofOrder(order.id().value())).thenReturn(List.of());
            return order;
        }

        @Test
        @DisplayName("a failed delivery whose return waits for Sales: the order is not held (P7c), and the release "
                + "refuses with DELIVERY_FAILURE_DECISION_PENDING - the page and the button agree")
        void heldForAReturnNamesTheDecisionSalesOwe() {
            Order order = returnWaitingForSales();
            assertThat(order.status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
            assertThat(order.heldForDeliveryFailure()).isFalse();
            assertThat(order.returnAwaitingDecision()).isTrue();

            OrderReleases.ReleaseReadiness readiness = service.readiness(order.id().value());

            assertThat(readiness.releasable()).isFalse();
            assertThat(readiness.reason()).isEqualTo(ErrorCode.DELIVERY_FAILURE_DECISION_PENDING.name());
        }

        @Test
        @DisplayName("held for another reason, nothing waiting for Sales: ORDER_ON_HOLD as before")
        void heldForAnotherReason() {
            Order order = scheduled(20);
            order.putOnHold(com.stockflow.order.api.HoldReason.CUSTOMER, "call back", STAFF, NOW);

            OrderReleases.ReleaseReadiness readiness = service.readiness(order.id().value());

            assertThat(readiness.releasable()).isFalse();
            assertThat(readiness.reason()).isEqualTo(OrderReleases.ReleaseReadiness.ON_HOLD);
        }
    }

    // ---- L5 / L7: the notices that follow the holds -----------------------------------------------------------------

    @Nested
    @DisplayName("L5 / L7: a short batch to the coordinators, a full one to the warehouse, once each")
    class BatchNotices {

        private final OrderRepository orders = mock(OrderRepository.class);
        private final ProductionOrderService productionOrders = mock(ProductionOrderService.class);
        private final OrderReleases releases = mock(OrderReleases.class);
        private final IdentityService identity = mock(IdentityService.class);
        private final Inbox inbox = mock(Inbox.class);
        private final BatchStockNotices notices = new BatchStockNotices(orders, productionOrders, releases, identity,
                inbox);
        private final UUID coordinator = UUID.randomUUID();
        private final UUID manager = UUID.randomUUID();
        private final UUID first = UUID.randomUUID();
        private final UUID second = UUID.randomUUID();
        private Order order;

        @BeforeEach
        void anOrderOfTwoBatches() {
            order = OrderFixtures.confirmed();
            when(orders.findById(order.id())).thenReturn(Optional.of(order));
            when(identity.notificationRecipientsHolding("production-orders:CREATE", null))
                    .thenReturn(List.of(new StaffContact(coordinator, "c@example.com")));
            when(identity.notificationRecipientsHolding("sales-order-releases:UPDATE", WAREHOUSE))
                    .thenReturn(List.of(new StaffContact(manager, "m@example.com")));
            when(inbox.post(any(), any())).thenReturn(1);
            UUID line = order.lines().getFirst().id();
            List<DeliveryBatch> schedule = List.of(
                    new DeliveryBatch(first, 1, null, null, List.of(new DeliveryBatch.Line(UUID.randomUUID(), line, 20))),
                    new DeliveryBatch(second, 2, null, null, List.of(new DeliveryBatch.Line(UUID.randomUUID(), line,
                            20))));
            when(productionOrders.shortage(order.id().value())).thenReturn(new ProductionOrderService.Shortage(order,
                    schedule, Map.of(first, Map.of(line, 0), second, Map.of(line, 12)), Map.of(), Map.of()));
            when(releases.readiness(order.id().value())).thenReturn(new OrderReleases.ReleaseReadiness(true, null,
                    "BATCH", first, 1, 20, 20, WAREHOUSE));
        }

        @Test
        @DisplayName("batch 2 lacks 12 cartons: the coordinators, keyed batch-short:<batch>, linked to its draw-up; "
                + "batch 1 is held in full: the warehouse managers of its warehouse, keyed batch-releasable:<batch>")
        void tellsBothOnce() {
            assertThat(notices.afterHolding(order.id().value())).isEqualTo(2);

            ArgumentCaptor<InboxMessage> toCoordinators = ArgumentCaptor.forClass(InboxMessage.class);
            verify(inbox).post(eq(List.of(coordinator)), toCoordinators.capture());
            assertThat(toCoordinators.getValue().dedupeKey()).isEqualTo("batch-short:" + second);
            assertThat(toCoordinators.getValue().title()).isEqualTo("Đợt 2 của đơn %s thiếu 12 thùng — cần lập đơn sản xuất"
                    .formatted(order.orderNumber().value()));
            assertThat(toCoordinators.getValue().link()).isEqualTo("/production/schedule?tab=batches&drawOrder=%s"
                    .formatted(order.id().value()) + "&drawBatch=2");
            ArgumentCaptor<InboxMessage> toManagers = ArgumentCaptor.forClass(InboxMessage.class);
            verify(inbox).post(eq(List.of(manager)), toManagers.capture());
            assertThat(toManagers.getValue().dedupeKey()).isEqualTo("batch-releasable:" + first);
            assertThat(toManagers.getValue().title()).isEqualTo("Đợt 1 của đơn %s đủ hàng — chờ xuất kho"
                    .formatted(order.orderNumber().value()));
        }

        @Test
        @DisplayName("told again (a redelivered event, a later put-away): the same keys, so the inbox posts nothing new")
        void idempotent() {
            notices.afterHolding(order.id().value());
            notices.afterHolding(order.id().value());

            ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
            verify(inbox, times(4)).post(any(), told.capture());
            assertThat(told.getAllValues()).extracting(InboxMessage::dedupeKey).containsExactly(
                    "batch-short:" + second, "batch-releasable:" + first, "batch-short:" + second,
                    "batch-releasable:" + first);
        }

        @Test
        @DisplayName("not releasable, nothing short: nobody is told; no warehouse chosen: nothing is even counted")
        void nothingToSay() {
            when(releases.readiness(order.id().value())).thenReturn(new OrderReleases.ReleaseReadiness(false,
                    "ORDER_STOCK_NOT_HELD", "BATCH", first, 1, 20, 0, WAREHOUSE));
            UUID line = order.lines().getFirst().id();
            when(productionOrders.shortage(order.id().value())).thenReturn(new ProductionOrderService.Shortage(order,
                    List.of(), Map.of(first, Map.of(line, 0)), Map.of(), Map.of()));
            assertThat(notices.afterHolding(order.id().value())).isZero();
            verify(inbox, never()).post(any(), any());

            Order unplaced = Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 6), UUID.randomUUID(),
                    UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
            unplaced.sendContract(STAFF, NOW);
            unplaced.contractSigned(false, false, STAFF, NOW);
            when(orders.findById(unplaced.id())).thenReturn(Optional.of(unplaced));
            assertThat(notices.afterHolding(unplaced.id().value())).isZero();
            verify(productionOrders, never()).shortage(unplaced.id().value());
        }
    }
}
