package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.OrderAmended;
import com.stockflow.contracts.QuoteMergeAskDecided;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * The bells of the project quote's later steps (flow audit 2026-12-03 §4, §6.4; design §9):
 *
 * <ul>
 *   <li>{@link QuoteMergeAskDecided} - the customer's ask to merge designs into a quote was decided. Absorbed or
 *       declined, the customer is told on the portal (their ask has an answer); withdrawn by the customer, Sales are
 *       (the ask they were to answer is gone). The decline reason Sales typed is never put in the bell (the Inbox rule:
 *       no typed text in a notice) - the request's chat card and page read it from the request itself.</li>
 *   <li>{@link OrderAmended} - a supplementary quote the customer accepted amended the order and reopened its
 *       contract: the customer and whoever looks after them today are told the order and its contract were revised by
 *       that supplement.</li>
 * </ul>
 *
 * <p>The quote numbers of a merge are the order module's, which this module does not read: the merge bell names no
 * quote and leads to the project, where the request names it. One inbox row per decision or amendment (the dedup keys
 * below), so a redelivered event tells nobody twice. Sales are reached as every Sales notice ({@link SalesNotices}): the
 * customer's owner or cover, else the Sales Managers marked "cần phân công".</p>
 */
@Component
class QuoteAmendmentNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(QuoteAmendmentNotificationListener.class);

    static final String MERGE_CATEGORY = "QUOTE_MERGE_ASK";
    static final String AMENDED_CATEGORY = "ORDER_AMENDED";

    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final SalesNotices sales;
    private final StaffNotices notices;
    private final NotificationSender sender;

    QuoteAmendmentNotificationListener(CustomerDirectory customers, Inbox inbox, SalesNotices sales,
                                       StaffNotices notices, NotificationSender sender) {
        this.customers = customers;
        this.inbox = inbox;
        this.sales = sales;
        this.notices = notices;
        this.sender = sender;
    }

    @ApplicationModuleListener
    public void on(QuoteMergeAskDecided event) {
        if ("WITHDRAWN".equals(event.outcome())) {
            tellSales(event.customerId(), mergeWithdrawn(event), "Merge ask " + event.requestId() + " withdrawn");
            return;
        }
        if (!"ABSORBED".equals(event.outcome()) && !"DECLINED".equals(event.outcome())) {
            return;
        }
        tellCustomer(event.customerId(), mergeDecided(event), "Merge ask " + event.requestId() + " "
                + LogSafe.text(event.outcome()));
    }

    @ApplicationModuleListener
    public void on(OrderAmended event) {
        String what = "Order " + LogSafe.text(event.orderNumber()) + " amended by "
                + LogSafe.text(event.supplementNumber());
        tellCustomer(event.customerId(), amendedForCustomer(event), what);
        tellSales(event.customerId(), amendedForSales(event), what);
    }

    private void tellCustomer(UUID customerId, InboxMessage message, String what) {
        UUID account = customerId == null ? null : customers.portalAccount(customerId).orElse(null);
        if (account == null) {
            log.info("{}: the customer has no portal account to tell", what);
            return;
        }
        int told = inbox.post(List.of(account), message);
        log.info("{}: customer {}", what, told == 1 ? "told" : "already told");
    }

    private void tellSales(UUID customerId, InboxMessage plain, String what) {
        SalesAudience audience = customerId == null ? null : sales.audiences().ofCustomer(customerId).orElse(null);
        List<StaffContact> recipients = audience == null ? List.of() : sales.contacts(audience);
        if (recipients.isEmpty()) {
            log.warn("{}: nobody looks after the customer and no manager is active; nobody was notified", what);
            return;
        }
        InboxMessage message = SalesNotices.marked(plain, audience.needsAssignment());
        int told = notices.deliver(recipients, message, emails -> sender.sendStaffNotice(emails, message,
                "staff_quote_amendment"));
        log.info("{}: {} account(s), {} newly told", what, recipients.size(), told);
    }

    static InboxMessage mergeDecided(QuoteMergeAskDecided event) {
        ResourceBundle texts = texts();
        boolean absorbed = "ABSORBED".equals(event.outcome());
        String prefix = absorbed ? "inbox.quoteMerge.absorbed." : "inbox.quoteMerge.declined.";
        return new InboxMessage(MERGE_CATEGORY, absorbed ? InboxSeverity.INFO : InboxSeverity.WARN,
                texts.getString(prefix + "title"), texts.getString(prefix + "body"),
                "/design-projects/" + event.projectId(), "DESIGN_PROJECT", event.projectId().toString(),
                "quote-merge-ask:%s:%s:%d".formatted(event.requestId(), event.outcome(), event.at().toEpochMilli()));
    }

    static InboxMessage mergeWithdrawn(QuoteMergeAskDecided event) {
        ResourceBundle texts = texts();
        return new InboxMessage(MERGE_CATEGORY, InboxSeverity.INFO, texts.getString("inbox.quoteMerge.withdrawn.title"),
                texts.getString(event.reopened() ? "inbox.quoteMerge.withdrawn.reopened"
                        : "inbox.quoteMerge.withdrawn.closed"),
                DesignQuoteRequestNotificationListener.PROJECT_LINK, "DESIGN_PROJECT", event.projectId().toString(),
                "quote-merge-ask:%s:%s:%d".formatted(event.requestId(), event.outcome(), event.at().toEpochMilli()));
    }

    static InboxMessage amendedForCustomer(OrderAmended event) {
        ResourceBundle texts = texts();
        return new InboxMessage(AMENDED_CATEGORY, InboxSeverity.INFO, texts.getString("inbox.orderAmended.title")
                .formatted(LogSafe.text(event.orderNumber()), LogSafe.text(event.supplementNumber())),
                body(texts, event), "/orders/" + event.orderId(), "ORDER", event.orderId().toString(),
                "order-amended:%s:customer".formatted(event.supplementQuoteId()));
    }

    static InboxMessage amendedForSales(OrderAmended event) {
        ResourceBundle texts = texts();
        return new InboxMessage(AMENDED_CATEGORY, InboxSeverity.INFO, texts.getString("inbox.orderAmended.title")
                .formatted(LogSafe.text(event.orderNumber()), LogSafe.text(event.supplementNumber())),
                body(texts, event), "/admin/orders/" + event.orderId(), "ORDER", event.orderId().toString(),
                "order-amended:%s:sales".formatted(event.supplementQuoteId()));
    }

    /** The contract's new revision when the order had one; otherwise only that the order changed. */
    private static String body(ResourceBundle texts, OrderAmended event) {
        return event.contractRevision() == null ? texts.getString("inbox.orderAmended.body.noContract")
                : texts.getString("inbox.orderAmended.body").formatted(event.contractRevision());
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
