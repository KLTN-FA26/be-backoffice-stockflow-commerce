package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.QuoteExpiringSoon;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * Tells the two sides of a sent quote that its validity is running out or has run out (quote follow-up A1, A2):
 *
 * <ul>
 *   <li>{@link QuoteExpiringSoon} - the customer gets a bell notice and an e-mail under the document switch
 *       ({@code stockflow.notification.email.customer.document-enabled}, on unless configured), as for the sending it
 *       follows up; whoever looks after the customer gets an inbox notice, so they can call before it lapses.</li>
 *   <li>{@link QuoteStatusChanged} to {@code EXPIRED} (only the sweep moves a quote there) - the customer gets a bell
 *       notice and whoever looks after the customer an inbox notice. Until then only the chat card changed, and nobody
 *       looking elsewhere learnt the deal had lapsed. No e-mail: the customer did not answer a quote that is now gone,
 *       and a mail about it asks nothing of them.</li>
 * </ul>
 *
 * <p>"Whoever looks after the customer" is the owner of today, the owner's cover, or with no active owner the Sales
 * Managers with the notice marked "cần phân công" ({@link SalesNotices}) - not who drew the quote up. Each notice is
 * keyed on the quote and its revision ({@code customer-quote:<id>:expiring:r<n>}, {@code quote:<id>:expired:r<n>}, ...),
 * so a redelivered event posts nothing twice. The texts name the quote number and its validity only. The bell first: a
 * mail attempt worth retrying throws to keep the publication, and the bell must not wait for the mail provider. {@code
 * @Async @TransactionalEventListener} for the reason {@link SalesDocumentNotificationListener} gives; the handlers are
 * public so the proxy advises them.</p>
 */
@Component
class QuoteValidityNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(QuoteValidityNotificationListener.class);

    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final SalesNotices sales;
    private final SalesDocumentEmailComposer composer;
    private final CustomerEmailDelivery delivery;

    QuoteValidityNotificationListener(CustomerDirectory customers, Inbox inbox, SalesNotices sales,
                                      SalesDocumentEmailComposer composer, CustomerEmailDelivery delivery) {
        this.customers = customers;
        this.inbox = inbox;
        this.sales = sales;
        this.composer = composer;
        this.delivery = delivery;
    }

    @Async
    @TransactionalEventListener
    public void on(QuoteExpiringSoon event) {
        String what = "Quote " + LogSafe.text(event.quoteNumber()) + " revision " + event.revision() + " expiring";
        tellCustomer(event.customerId(), customerExpiring(event), what);
        tellSales(event.customerId(), salesExpiring(event), what);
        delivery.deliver(composer.quoteExpiring(event));
    }

    @Async
    @TransactionalEventListener
    public void on(QuoteStatusChanged event) {
        if (!expired(event)) {
            return;
        }
        String what = "Quote " + LogSafe.text(event.quoteNumber()) + " revision " + event.revision() + " expired";
        tellCustomer(event.customerId(), customerExpired(event), what);
        tellSales(event.customerId(), salesExpired(event), what);
    }

    /** Whether the move is the sweep's SENT to EXPIRED, the one both sides are told of. */
    static boolean expired(QuoteStatusChanged event) {
        return "EXPIRED".equals(event.toStatus()) && event.customerId() != null;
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

    private void tellSales(UUID customerId, InboxMessage message, String what) {
        SalesAudience audience = customerId == null ? null : sales.audiences().ofCustomer(customerId).orElse(null);
        if (audience == null || audience.userIds().isEmpty()) {
            log.warn("{}: nobody looks after the customer and no manager is active - no Sales account was told", what);
            return;
        }
        int told = inbox.post(audience.userIds(), SalesNotices.marked(message, audience.needsAssignment()));
        log.info("{}: {} Sales account(s) newly told{}", what, told,
                audience.needsAssignment() ? " (the customer needs an owner)" : "");
    }

    static InboxMessage customerExpiring(QuoteExpiringSoon event) {
        ResourceBundle texts = texts();
        String number = LogSafe.text(event.quoteNumber());
        String until = SalesDocumentEmailComposer.validUntil(event.validUntil());
        return new InboxMessage(SalesDocumentNotificationListener.QUOTE_CATEGORY, InboxSeverity.WARN,
                texts.getString("inbox.customerQuote.expiring.title").formatted(number),
                texts.getString("inbox.customerQuote.expiring.body").formatted(number, until),
                SalesDocumentEmailComposer.quotePage(event.quoteId()), "QUOTE", event.quoteId().toString(),
                "customer-quote:%s:expiring:r%d".formatted(event.quoteId(), event.revision()));
    }

    static InboxMessage salesExpiring(QuoteExpiringSoon event) {
        ResourceBundle texts = texts();
        String number = LogSafe.text(event.quoteNumber());
        String until = SalesDocumentEmailComposer.validUntil(event.validUntil());
        return new InboxMessage("QUOTE", InboxSeverity.WARN,
                texts.getString("inbox.quote.expiring.title").formatted(number),
                texts.getString("inbox.quote.expiring.body").formatted(number, until),
                salesPage(event.quoteId()), "QUOTE", event.quoteId().toString(),
                "quote:%s:expiring:r%d".formatted(event.quoteId(), event.revision()));
    }

    static InboxMessage customerExpired(QuoteStatusChanged event) {
        ResourceBundle texts = texts();
        String number = LogSafe.text(event.quoteNumber());
        return new InboxMessage(SalesDocumentNotificationListener.QUOTE_CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.customerQuote.expired.title").formatted(number),
                texts.getString("inbox.customerQuote.expired.body").formatted(number),
                SalesDocumentEmailComposer.quotePage(event.quoteId()), "QUOTE", event.quoteId().toString(),
                "customer-quote:%s:expired:r%d".formatted(event.quoteId(), event.revision()));
    }

    static InboxMessage salesExpired(QuoteStatusChanged event) {
        ResourceBundle texts = texts();
        String number = LogSafe.text(event.quoteNumber());
        return new InboxMessage("QUOTE", InboxSeverity.WARN,
                texts.getString("inbox.quote.expired.title").formatted(number),
                texts.getString("inbox.quote.expired.body").formatted(number),
                salesPage(event.quoteId()), "QUOTE", event.quoteId().toString(),
                "quote:%s:expired:r%d".formatted(event.quoteId(), event.revision()));
    }

    /** The back-office page of a quote (the back office's route {@code /admin/quotes/{id}}). */
    static String salesPage(UUID quoteId) {
        return "/admin/quotes/" + quoteId;
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
