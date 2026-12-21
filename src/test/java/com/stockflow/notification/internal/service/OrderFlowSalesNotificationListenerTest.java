package com.stockflow.notification.internal.service;

import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderReleased;
import com.stockflow.contracts.VehicleHandedOver;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import com.stockflow.notification.api.SalesOrderDirectory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Quote rework B4.3 (LUONG-NGHIEP-VU §7.2): the three notices Sales get as an order's goods move - released, on the
 * vehicle, delivered - to whoever looks after the order's customer, once each.
 */
class OrderFlowSalesNotificationListenerTest {

    private final IdentityService identity = mock(IdentityService.class);
    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final SalesOrderDirectory orders = mock(SalesOrderDirectory.class);
    private final Inbox inbox = mock(Inbox.class);
    private final OrderFlowSalesNotificationListener listener = new OrderFlowSalesNotificationListener(
            new SalesNotices(audiences, new StaffDirectory(identity), mock(SalesStaff.class)), orders, inbox);

    private final UUID orderId = UUID.randomUUID();
    private final UUID batchId = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final Instant at = Instant.parse("2026-12-15T03:00:00Z");

    @Test
    @DisplayName("released: the owner reads 'Đơn ... đã xuất kho' with the number read from order, once per batch")
    @SuppressWarnings("unchecked")
    void released() {
        when(orders.orderNumber(orderId)).thenReturn(Optional.of("SO-0001"));
        when(audiences.ofOrder(orderId)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));

        listener.on(new OrderReleased(orderId, "DNI", at, batchId));

        ArgumentCaptor<Collection<UUID>> who = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<InboxMessage> message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(who.capture(), message.capture());
        assertThat(who.getValue()).containsExactly(owner);
        InboxMessage told = message.getValue();
        assertThat(told.category()).isEqualTo("ORDER_PROGRESS");
        assertThat(told.severity()).isEqualTo(InboxSeverity.INFO);
        assertThat(told.title()).isEqualTo("Đơn SO-0001 đã xuất kho");
        assertThat(told.body()).contains("DNI", "SO-0001");
        assertThat(told.link()).isEqualTo("/admin/orders/" + orderId);
        assertThat(told.sourceType()).isEqualTo("ORDER");
        assertThat(told.sourceId()).isEqualTo(orderId.toString());
        assertThat(told.dedupeKey()).isEqualTo("sales-order-released:" + orderId + ":" + batchId);
    }

    @Test
    @DisplayName("released twice for the same batch (its held part first, then in full): the same key - told once")
    void releasedTwiceIsOneNotice() {
        InboxMessage first = OrderFlowSalesNotificationListener.released(new OrderReleased(orderId, "DNI", at,
                batchId), "SO-0001");
        InboxMessage again = OrderFlowSalesNotificationListener.released(new OrderReleased(orderId, "DNI",
                at.plusSeconds(3600), batchId), "SO-0001");
        assertThat(again.dedupeKey()).isEqualTo(first.dedupeKey());
        assertThat(OrderFlowSalesNotificationListener.released(new OrderReleased(orderId, "DNI", at), "SO-0001")
                .dedupeKey()).isEqualTo("sales-order-released:" + orderId + ":order");
        assertThat(OrderFlowSalesNotificationListener.released(new OrderReleased(orderId, "DNI", at,
                UUID.randomUUID()), "SO-0001").dedupeKey()).as("another batch is another notice")
                .isNotEqualTo(first.dedupeKey());
    }

    @Test
    @DisplayName("an unknown order is not told")
    void releasedUnknownOrder() {
        when(orders.orderNumber(orderId)).thenReturn(Optional.empty());

        listener.on(new OrderReleased(orderId, "DNI", at, batchId));

        verify(inbox, never()).post(any(), any());
    }

    @Test
    @DisplayName("on the vehicle: the plate and the order, once per vehicle and order; never the driver's phone")
    void vehicle() {
        when(audiences.ofOrder(orderId)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
        UUID loadId = UUID.randomUUID();
        VehicleHandedOver event = new VehicleHandedOver(UUID.randomUUID(), loadId, "SFC-DNI-261215-001-3",
                UUID.randomUUID(), orderId, "SO-0001", UUID.randomUUID(), null, "51C-123.45", at, "Tài xế A");

        listener.on(event);

        ArgumentCaptor<InboxMessage> message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(any(), message.capture());
        assertThat(message.getValue().title()).isEqualTo("Đơn SO-0001: xe đã nhận hàng");
        assertThat(message.getValue().body()).contains("51C-123.45", "SO-0001");
        assertThat(message.getValue().dedupeKey()).isEqualTo("sales-vehicle-handed-over:" + loadId + ":" + orderId);
        verify(orders, never()).orderNumber(any());
    }

    @Test
    @DisplayName("delivered: once per shipment, worded as one delivery of the order - an order of several batches is "
            + "not delivered by its first (SOAT-CODE-4 #9); the whole order at once has its own key")
    void delivered() {
        when(audiences.ofOrder(orderId)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
        UUID shipmentId = UUID.randomUUID();

        listener.on(new OrderDelivered(orderId, "SO-0001", UUID.randomUUID(), null, BigDecimal.TEN, null, "VND",
                null, at, shipmentId, null));

        ArgumentCaptor<InboxMessage> message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(any(), message.capture());
        assertThat(message.getValue().title()).isEqualTo("Đơn SO-0001: một chuyến đã giao");
        assertThat(message.getValue().body()).isEqualTo("Một chuyến hàng của đơn SO-0001 đã giao tới khách.");
        assertThat(message.getValue().dedupeKey()).isEqualTo("sales-order-delivered:" + orderId + ":" + shipmentId);
        assertThat(OrderFlowSalesNotificationListener.delivered(new OrderDelivered(orderId, "SO-0001",
                UUID.randomUUID(), null, BigDecimal.TEN, null, "VND", null, at)).dedupeKey())
                .isEqualTo("sales-order-delivered:" + orderId + ":order");
    }

    @Test
    @DisplayName("no active owner: the Sales Managers read it marked 'cần phân công'")
    @SuppressWarnings("unchecked")
    void noOwnerMarked() {
        UUID manager = UUID.randomUUID();
        when(audiences.ofOrder(orderId)).thenReturn(Optional.of(new SalesAudience(List.of(manager), true)));

        listener.on(new OrderDelivered(orderId, "SO-0001", UUID.randomUUID(), null, BigDecimal.TEN, null, "VND",
                null, at, UUID.randomUUID(), null));

        ArgumentCaptor<Collection<UUID>> who = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<InboxMessage> message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, times(1)).post(who.capture(), message.capture());
        assertThat(who.getValue()).containsExactly(manager);
        assertThat(message.getValue().body()).contains("Cần phân công");
    }

    @Test
    @DisplayName("nobody to tell is logged, not thrown")
    void nobodyToTell() {
        when(audiences.ofOrder(orderId)).thenReturn(Optional.empty());

        listener.on(new OrderDelivered(orderId, "SO-0001", UUID.randomUUID(), null, BigDecimal.TEN, null, "VND",
                null, at, UUID.randomUUID(), null));

        verify(inbox, never()).post(any(), any());
    }
}
