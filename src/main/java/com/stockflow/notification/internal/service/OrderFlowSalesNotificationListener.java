package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderReleased;
import com.stockflow.contracts.VehicleHandedOver;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import com.stockflow.notification.api.SalesOrderDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * Tells the Sales who look after an order's customer where its goods are (quote rework B4.3; LUONG-NGHIEP-VU §7.2):
 * "Đơn đã xuất kho" when the warehouse releases it ({@link OrderReleased}), "Xe đã nhận hàng" when a vehicle signs for
 * its goods and leaves ({@link VehicleHandedOver}), "Đã giao" when a delivery of it is recorded
 * ({@link OrderDelivered}). An in-app notice each, nothing by e-mail; the customer hears of the vehicle and the delivery
 * through their own listeners.
 *
 * <p>Who is told is {@link SalesNotices}' one rule: the customer's owner or the owner's cover, else the Sales Managers
 * with the notice marked "cần phân công" - asked when the notice is written, never every salesperson.
 * {@code OrderReleased} carries no order number, so it is read through {@link SalesOrderDirectory} (implemented by
 * order: notification may not call it).</p>
 *
 * <p>Once each (the inbox's dedupe key): per released batch ({@code sales-order-released:<order>:<batch>}; the
 * whole order when it has no batch) - a batch whose held part went first and is then released in full is told once -,
 * per vehicle and order ({@code sales-vehicle-handed-over:<load>:<order>}), per delivered shipment
 * ({@code sales-order-delivered:<order>:<shipment>}). A redelivered event tells nobody twice. System text only -
 * numbers, codes and the plate; titles and bodies are never logged.</p>
 */
@Component
class OrderFlowSalesNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(OrderFlowSalesNotificationListener.class);

    static final String CATEGORY = "ORDER_PROGRESS";
    static final String SOURCE_TYPE = "ORDER";
    /** Stands for a missing batch, shipment or code in a dedupe key or a text. */
    private static final String WHOLE = "order";

    private final SalesNotices sales;
    private final SalesOrderDirectory orders;
    private final Inbox inbox;

    OrderFlowSalesNotificationListener(SalesNotices sales, SalesOrderDirectory orders, Inbox inbox) {
        this.sales = sales;
        this.orders = orders;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(OrderReleased event) {
        String orderNumber = orders.orderNumber(event.orderId()).orElse(null);
        if (orderNumber == null) {
            log.warn("Order {} was released but is unknown; Sales not told", event.orderId());
            return;
        }
        tell(event.orderId(), released(event, orderNumber), "released");
    }

    @ApplicationModuleListener
    public void on(VehicleHandedOver event) {
        tell(event.orderId(), vehicle(event), "on load " + LogSafe.text(event.loadCode()));
    }

    @ApplicationModuleListener
    public void on(OrderDelivered event) {
        tell(event.orderId(), delivered(event), "delivered");
    }

    private void tell(UUID orderId, InboxMessage message, String what) {
        SalesAudience audience = sales.audiences().ofOrder(orderId).orElse(null);
        if (audience == null || audience.userIds().isEmpty()) {
            log.warn("Order {} {}: no Sales to tell", orderId, what);
            return;
        }
        int told = inbox.post(audience.userIds(), SalesNotices.marked(message, audience.needsAssignment()));
        log.info("Order {} {}: {} Sales recipient(s), {} newly told", orderId, what, audience.userIds().size(), told);
    }

    static InboxMessage released(OrderReleased event, String orderNumber) {
        ResourceBundle texts = texts();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.sales.order.released.title").formatted(orderNumber),
                texts.getString("inbox.sales.order.released.body").formatted(orDash(event.warehouseCode()),
                        orderNumber),
                link(event.orderId()), SOURCE_TYPE, event.orderId().toString(),
                "sales-order-released:%s:%s".formatted(event.orderId(),
                        event.deliveryBatchId() == null ? WHOLE : event.deliveryBatchId()));
    }

    static InboxMessage vehicle(VehicleHandedOver event) {
        ResourceBundle texts = texts();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.sales.order.vehicle.title").formatted(orDash(event.orderNumber())),
                texts.getString("inbox.sales.order.vehicle.body").formatted(orDash(event.vehiclePlate()),
                        orDash(event.orderNumber())),
                link(event.orderId()), SOURCE_TYPE, event.orderId().toString(),
                "sales-vehicle-handed-over:%s:%s".formatted(event.loadId(), event.orderId()));
    }

    static InboxMessage delivered(OrderDelivered event) {
        ResourceBundle texts = texts();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.sales.order.delivered.title").formatted(orDash(event.orderNumber())),
                texts.getString("inbox.sales.order.delivered.body").formatted(orDash(event.orderNumber())),
                link(event.orderId()), SOURCE_TYPE, event.orderId().toString(),
                "sales-order-delivered:%s:%s".formatted(event.orderId(),
                        event.shipmentId() == null ? WHOLE : event.shipmentId()));
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }

    private static String link(UUID orderId) {
        return "/admin/orders/" + orderId;
    }

    private static String orDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}
