package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.ProductionHandedOver;
import com.stockflow.contracts.ProductionHandoverCountedShort;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * The two messages of a production handover, in the in-app inbox only: the warehouse is told that finished cartons
 * wait to be counted (INFO), and the coordinator that fewer were counted than handed over (WARN), since those are to be
 * made again. Who is told follows the permission each step needs (house rule P8), at the receipt's warehouse. A
 * redelivered event tells nobody twice.
 */
@Component
class ProductionHandoverNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ProductionHandoverNotificationListener.class);

    static final String CATEGORY = "PRODUCTION_ORDER";
    static final String SOURCE_TYPE = "PRODUCTION_ORDER";
    /** Who counts the cartons. */
    static final String WAREHOUSE = "procurement-goods-receipts:CREATE";
    /** Who hands them over. */
    static final String COORDINATORS = "production-handovers:CREATE";

    private final StaffDirectory staff;
    private final Inbox inbox;

    ProductionHandoverNotificationListener(StaffDirectory staff, Inbox inbox) {
        this.staff = staff;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(ProductionHandedOver event) {
        post(WAREHOUSE, event.warehouseId(), event.receiptNumber(), message(InboxSeverity.INFO,
                text("inbox.production-handover.waiting.title").formatted(event.cartons(), event.productionOrderCode()),
                text("inbox.production-handover.waiting.body").formatted(event.receiptNumber()),
                "/procurement/goods-receipts/" + event.receiptId(), event.productionOrderId(),
                "production-handed-over:" + event.receiptId()));
    }

    @ApplicationModuleListener
    public void on(ProductionHandoverCountedShort event) {
        post(COORDINATORS, event.warehouseId(), event.receiptNumber(), message(InboxSeverity.WARN,
                text("inbox.production-handover.short.title").formatted(event.productionOrderCode(),
                        event.handedOverCartons() - event.countedCartons()),
                text("inbox.production-handover.short.body").formatted(event.receiptNumber(),
                        event.handedOverCartons(), event.countedCartons()),
                "/production/orders/" + event.productionOrderId(), event.productionOrderId(),
                "production-handover-short:" + event.receiptId()));
    }

    private void post(String permission, UUID warehouseId, String receiptNumber, InboxMessage message) {
        List<UUID> people = staff.activeHolders(permission, warehouseId).stream().map(StaffContact::userId)
                .filter(Objects::nonNull).distinct().toList();
        if (people.isEmpty()) {
            log.warn("Handover {}: nobody holds {} to be told", LogSafe.text(receiptNumber), permission);
            return;
        }
        int told = inbox.post(people, message);
        log.info("Handover {}: {} person(s) told", LogSafe.text(receiptNumber), told);
    }

    private static InboxMessage message(InboxSeverity severity, String title, String body, String link,
                                        UUID productionOrderId, String dedupeKey) {
        return new InboxMessage(CATEGORY, severity,
                title.length() <= InboxMessage.TITLE_MAX ? title : title.substring(0, InboxMessage.TITLE_MAX), body,
                link, SOURCE_TYPE, productionOrderId.toString(), dedupeKey);
    }

    private static String text(String key) {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi")).getString(key);
    }
}
