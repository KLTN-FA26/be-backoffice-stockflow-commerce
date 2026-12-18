package com.stockflow.notification.internal.service;

import com.stockflow.contracts.CustomerFaultFeeAwaited;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.ResourceBundle;

/**
 * Accounting hear of a fee they have to enter (owner decision 18/12/2026): a redelivery Sales decided for the customer's
 * fault, or an address changed after signing. The audience is whoever may enter it - the permission, never a role name -
 * and the notice links to their worklist. Idempotent per subject: a replay posts nothing new.
 */
@Component
class CustomerFaultFeeNotificationListener {

    static final String REDELIVERY_AUDIENCE = "sales-redelivery-fees:CREATE";
    static final String ADDRESS_CHANGE_AUDIENCE = "sales-address-change-fees:CREATE";

    private final StaffDirectory staff;
    private final Inbox inbox;

    CustomerFaultFeeNotificationListener(StaffDirectory staff, Inbox inbox) {
        this.staff = staff;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(CustomerFaultFeeAwaited event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        boolean redelivery = event.kind() == CustomerFaultFeeAwaited.Kind.REDELIVERY;
        String key = redelivery ? "inbox.fee.redelivery" : "inbox.fee.address-change";
        inbox.post(staff.activeHolders(redelivery ? REDELIVERY_AUDIENCE : ADDRESS_CHANGE_AUDIENCE, null).stream()
                        .map(StaffContact::userId).distinct().toList(),
                new InboxMessage(redelivery ? "REDELIVERY_FEE" : "ADDRESS_CHANGE_FEE", InboxSeverity.INFO,
                        texts.getString(key + ".title"), texts.getString(key + ".body").formatted(event.orderNumber()),
                        redelivery ? "/admin/payment/redelivery-fees" : "/admin/payment/address-change-fees",
                        redelivery ? "DELIVERY_FAILURE_CASE" : "ORDER_ADDRESS_CHANGE", event.subjectId().toString(),
                        "fee-awaited:" + event.kind() + ":" + (redelivery ? event.decisionId() : event.subjectId())));
    }
}
