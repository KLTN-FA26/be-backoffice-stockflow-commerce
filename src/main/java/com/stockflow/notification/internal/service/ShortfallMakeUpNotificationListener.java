package com.stockflow.notification.internal.service;

import com.stockflow.contracts.ShortfallMakeUpAwaited;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.ResourceBundle;

/**
 * The Production Coordinators hear that a make-up delivery waits for them to choose a workshop (owner 22/12/2026).
 * The audience is whoever may draw the production order up - the permission, never a role name - at its warehouse. Once
 * per announcement - a carton lost later is told again - so a replay posts nothing new.
 */
@Component
class ShortfallMakeUpNotificationListener {

    static final String AUDIENCE = "production-orders:CREATE";

    private final StaffDirectory staff;
    private final Inbox inbox;

    ShortfallMakeUpNotificationListener(StaffDirectory staff, Inbox inbox) {
        this.staff = staff;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(ShortfallMakeUpAwaited event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        inbox.post(staff.activeHolders(AUDIENCE, event.warehouseId()).stream().map(StaffContact::userId).distinct()
                .toList(), new InboxMessage("PRODUCTION_ORDER", InboxSeverity.WARN,
                texts.getString("inbox.make-up-production.title").formatted(event.orderNumber()),
                texts.getString("inbox.make-up-production.body").formatted(event.cardCode(),
                        String.join(", ", event.skus())),
                "/admin/orders/" + event.orderId(), "DELIVERY_SHORTFALL", event.cardId().toString(),
                "make-up-production:" + event.cardId() + ":" + event.eventId()));
    }
}
