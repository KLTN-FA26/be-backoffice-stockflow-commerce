package com.stockflow.notification.internal.service;

import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.ResourceBundle;

/**
 * The bell precedes mail, so a provider outage cannot hide a reminder; retries reuse both delivery keys. A module
 * listener, like the other payment notices, so a reminder that failed stays in the publication registry and is retried
 * instead of being lost with an async thread.
 */
@Component
class InstallmentReminderNotificationListener {
    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final SalesNotices sales;
    private final CustomerEmailComposer wording;
    private final CustomerEmailDelivery delivery;
    private final String storefront;

    InstallmentReminderNotificationListener(CustomerDirectory customers, Inbox inbox, SalesNotices sales,
            CustomerEmailComposer wording, CustomerEmailDelivery delivery,
            @Value("${stockflow.notification.storefront-url:}") String storefront) {
        this.customers = customers;
        this.inbox = inbox;
        this.sales = sales;
        this.wording = wording;
        this.delivery = delivery;
        this.storefront = storefront.strip().replaceAll("/+$", "");
    }

    @ApplicationModuleListener
    public void on(InstallmentReminderDue event) {
        ResourceBundle texts = wording.bundle();
        String title = texts.getString("inbox.installment.reminder." + event.kind());
        String body = texts.getString("inbox.installment.reminder.body").formatted(event.contractNumber(),
                event.seq(), CustomerEmailComposer.money(event.outstanding(), event.currency()));
        if (event.kind().equals("PACKING")) {
            // "Pay to ship" unless a live deliver-before-payment grant lifts this installment: then still owed, but
            // the goods may leave (an installment tied to no batch is never lifted).
            body = event.deliveryBatchSeq() == null
                    ? texts.getString("inbox.installment.packing.unbatched").formatted(body)
                    : texts.getString(Boolean.TRUE.equals(event.handoverGranted())
                            ? "inbox.installment.packing.body.granted" : "inbox.installment.packing.body")
                            .formatted(event.deliveryBatchSeq(), body);
        }
        String key = "payment:" + event.kind() + ":" + event.sourceId();
        String link = "/account/payments?installment=" + event.installmentId();
        String customerBody = body;
        if (!Boolean.TRUE.equals(event.customerSuppressed())) {
            customers.portalAccount(event.customerId()).ifPresent(account -> inbox.post(List.of(account),
                    new InboxMessage("PAYMENT_REMINDER", InboxSeverity.WARN, title, customerBody, link, "INSTALLMENT",
                            event.installmentId().toString(), key)));
        }
        if (event.kind().equals("ONE_DAY_OVERDUE") || event.kind().equals("SEVEN_DAYS_OVERDUE")) {
            // Share the first-overdue alert's key, so the legacy scan and this schedule cannot tell Sales twice.
            String staffKey = event.kind().equals("ONE_DAY_OVERDUE")
                    ? "installment-overdue:" + event.installmentId() + ":" + event.reminderDate() : key;
            sales.audiences().ofCustomer(event.customerId()).ifPresent(audience -> inbox.post(audience.userIds(),
                    SalesNotices.marked(new InboxMessage("PAYMENT_REMINDER", InboxSeverity.WARN, title, customerBody,
                            "/admin/orders/" + event.orderId(), "INSTALLMENT", event.installmentId().toString(),
                            staffKey), audience.needsAssignment())));
        }
        message(event).ifPresent(delivery::deliver);
    }

    Optional<CustomerMessage> message(InstallmentReminderDue event) {
        if (Boolean.TRUE.equals(event.customerSuppressed())) {
            return Optional.empty();
        }
        return Optional.of(new CustomerMessage("payment." + event.kind(),
                event.sourceId(), event.customerId(), null, name -> {
                    ResourceBundle texts = wording.bundle();
                    return wording.content(texts, "payment.reminder", name, event.contractNumber(), List.of(
                            new EmailContent.Fact(texts.getString("email.payment.reminder.kind"),
                                    texts.getString("inbox.installment.reminder." + event.kind())),
                            new EmailContent.Fact(texts.getString("email.payment.reminder.amount"),
                                    CustomerEmailComposer.money(event.outstanding(), event.currency())),
                            new EmailContent.Fact(texts.getString("email.payment.reminder.link"),
                                    storefront + "/account/payments?installment=" + event.installmentId())), null,
                            List.of());
                }));
    }
}
