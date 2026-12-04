package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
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
 * Tells the customer that Sales sent them something to answer (flow audit 2026-12-03, round 3, G1): a quote, a
 * supplementary quote amending their order, or the sales contract to sign. Until then only the chat card said so, and
 * a customer not looking at the chat learnt of it from nobody. Two ways, as {@link SampleRoundNotificationListener}
 * does:
 *
 * <ol>
 *   <li><b>The bell, always</b>: a notice in the portal account's inbox linking to the storefront page that answers it
 *       - the quote's ({@code /account/quotes/{id}}) or, for a contract, its order's ({@code /account/orders/{id}}) -
 *       once per sending ({@code customer-quote:<quote>:sent:<moment>}, {@code customer-contract:<contract>:sent:<moment>}),
 *       so a revision sent again is news again. A customer whose portal account is not activated has no inbox;
 *       nothing is posted.</li>
 *   <li><b>An e-mail</b> to the customer's contact address with the link ({@link SalesDocumentEmailComposer}), sent
 *       once, logged and retried by the machinery every customer message uses ({@link CustomerEmailDelivery},
 *       {@link CustomerEmailRetry}); its own switch, {@code stockflow.notification.email.customer.document-enabled}.</li>
 * </ol>
 *
 * <p>The card in the chat is the chat module's, from the same events. Every other move of a quote or a contract is the
 * customer's own or ends what they were asked to answer, and tells them nothing here. The notice names the document's
 * number only - no price, no text anyone typed. The notice first: a mail attempt worth retrying throws to keep the
 * publication, and the bell must not wait for the mail provider. {@code @Async @TransactionalEventListener}, not
 * {@code @ApplicationModuleListener}, for the reason {@link OrderNotificationListener} gives: no transaction held across
 * the call to the mail provider. The handlers are public so the proxy advises them.</p>
 */
@Component
class SalesDocumentNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(SalesDocumentNotificationListener.class);

    static final String QUOTE_CATEGORY = "QUOTE";
    static final String CONTRACT_CATEGORY = "SALES_CONTRACT";

    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final SalesDocumentEmailComposer composer;
    private final CustomerEmailDelivery delivery;

    SalesDocumentNotificationListener(CustomerDirectory customers, Inbox inbox, SalesDocumentEmailComposer composer,
                                      CustomerEmailDelivery delivery) {
        this.customers = customers;
        this.inbox = inbox;
        this.composer = composer;
        this.delivery = delivery;
    }

    @Async
    @TransactionalEventListener
    public void on(QuoteStatusChanged event) {
        if (!SalesDocumentEmailComposer.sent(event)) {
            return;
        }
        tell(event.customerId(), quoteSent(event), "Quote " + LogSafe.text(event.quoteNumber()) + " sent");
        composer.quoteSent(event).ifPresent(delivery::deliver);
    }

    @Async
    @TransactionalEventListener
    public void on(SalesContractStatusChanged event) {
        if (!SalesDocumentEmailComposer.sent(event)) {
            return;
        }
        tell(event.customerId(), contractSent(event), "Contract " + LogSafe.text(event.contractNumber()) + " sent");
        composer.contractSent(event).ifPresent(delivery::deliver);
    }

    private void tell(UUID customerId, InboxMessage message, String what) {
        UUID account = customers.portalAccount(customerId).orElse(null);
        if (account == null) {
            log.info("{}: the customer has no portal account to tell", what);
            return;
        }
        int told = inbox.post(List.of(account), message);
        log.info("{}: customer {}", what, told == 1 ? "told" : "already told");
    }

    static InboxMessage quoteSent(QuoteStatusChanged event) {
        ResourceBundle texts = texts();
        String prefix = SalesDocumentEmailComposer.supplement(event.quoteNumber()) ? "inbox.customerSupplement.sent."
                : "inbox.customerQuote.sent.";
        String number = LogSafe.text(event.quoteNumber());
        return new InboxMessage(QUOTE_CATEGORY, InboxSeverity.INFO, texts.getString(prefix + "title").formatted(number),
                texts.getString(prefix + "body").formatted(number),
                SalesDocumentEmailComposer.quotePage(event.quoteId()), "QUOTE", event.quoteId().toString(),
                "customer-quote:%s:sent:%d".formatted(event.quoteId(),
                        SalesDocumentEmailComposer.millis(event.occurredAt())));
    }

    static InboxMessage contractSent(SalesContractStatusChanged event) {
        ResourceBundle texts = texts();
        String contract = LogSafe.text(event.contractNumber());
        String order = LogSafe.text(event.orderNumber());
        return new InboxMessage(CONTRACT_CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.customerContract.sent.title").formatted(contract, order),
                texts.getString("inbox.customerContract.sent.body").formatted(contract, order),
                SalesDocumentEmailComposer.orderPage(event.orderId()), "SALES_CONTRACT", event.contractId().toString(),
                "customer-contract:%s:sent:%d".formatted(event.contractId(),
                        SalesDocumentEmailComposer.millis(event.occurredAt())));
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
