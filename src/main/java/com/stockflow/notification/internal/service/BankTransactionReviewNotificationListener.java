package com.stockflow.notification.internal.service;

import com.stockflow.contracts.BankTransactionReviewQueued;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.ResourceBundle;

/** Accountants hear of a queued transfer without changing matching or recording a receipt. */
@Component
class BankTransactionReviewNotificationListener {
    private final StaffDirectory staff;
    private final Inbox inbox;

    BankTransactionReviewNotificationListener(StaffDirectory staff, Inbox inbox) {
        this.staff = staff;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(BankTransactionReviewQueued event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        inbox.post(staff.activeHolders("payment-bank-transactions:UPDATE", null).stream()
                        .map(StaffContact::userId).distinct().toList(),
                new InboxMessage("BANK_REVIEW", InboxSeverity.WARN, texts.getString("inbox.bank.review.title"),
                        texts.getString("inbox.bank.review.body"), "/admin/payment/bank-transactions",
                        "BANK_TRANSACTION", event.transactionId().toString(),
                        "bank-review:" + event.transactionId() + ":" + event.queuedAt()));
    }
}
