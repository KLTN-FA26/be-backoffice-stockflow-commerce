package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.ProductionOrderStopRefusedByDraftReceipts;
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
 * A production order could not be cancelled or closed because goods receipts against it are still drafts (4A-5; owner
 * decision UNH-DRAFT-RCPT, 29/11): those who confirm or cancel goods receipts at the warehouse that receives it
 * ({@value #WAREHOUSE_AUDIENCE}) are told which receipts to cancel. One message per person per production order and set
 * of receipts ({@code production-order:<id>:draft-receipts:<numbers>}), so pressing the button again before the drafts go
 * tells nobody twice. System text only; titles and bodies are never logged.
 */
@Component
class ProductionOrderDraftReceiptNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ProductionOrderDraftReceiptNotificationListener.class);

    static final String CATEGORY = "PRODUCTION_ORDER_DRAFT_RECEIPT";
    static final String SOURCE_TYPE = "PRODUCTION_ORDER";
    /** Who confirms or cancels a goods receipt (the receipt's own endpoints). */
    static final String WAREHOUSE_AUDIENCE = "procurement-goods-receipts:UPDATE";

    private final StaffDirectory staff;
    private final Inbox inbox;

    ProductionOrderDraftReceiptNotificationListener(StaffDirectory staff, Inbox inbox) {
        this.staff = staff;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(ProductionOrderStopRefusedByDraftReceipts event) {
        List<UUID> people = staff.activeHolders(WAREHOUSE_AUDIENCE, event.receivingWarehouseId()).stream()
                .map(StaffContact::userId).filter(Objects::nonNull).distinct().toList();
        int told = inbox.post(people, message(event));
        log.info("Production order {}: {} draft receipt(s) block it - {} person(s), {} newly told", event.productionOrderId(),
                event.receiptNumbers().size(), people.size(), told);
    }

    static InboxMessage message(ProductionOrderStopRefusedByDraftReceipts event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        String code = LogSafe.text(event.code());
        String numbers = LogSafe.text(String.join(", ", event.receiptNumbers()));
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                cut(texts.getString("inbox.productionOrder.draftReceipts.title").formatted(code),
                        InboxMessage.TITLE_MAX),
                cut(texts.getString("inbox.productionOrder.draftReceipts.body").formatted(code, numbers),
                        InboxMessage.BODY_MAX),
                "/admin/receipts", SOURCE_TYPE,
                event.productionOrderId().toString(),
                cut("production-order:" + event.productionOrderId() + ":draft-receipts:" + numbers,
                        InboxMessage.DEDUPE_KEY_MAX));
    }

    private static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
