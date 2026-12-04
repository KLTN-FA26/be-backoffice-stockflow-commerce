package com.stockflow.notification.internal.service;

import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.SampleRoundReminderDue;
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
 * Tells the customer about their print sample (owner decision 2026-12-03, D134): a round opened for them to look at,
 * more photos or videos added to the round waiting, and the reminder of a round waiting longer than the business
 * allows. Two ways, as {@link EInvoiceIssuedNotificationListener} does:
 *
 * <ol>
 *   <li><b>The bell, always</b>: a notice in the portal account's inbox linking to the storefront's print-sample page,
 *       once per round opened ({@code sample-round:<round>:opened}), per batch of photos
 *       ({@code ...:media:<moment>}) and per reminder day ({@code ...:reminder:<day>}). A customer whose portal account
 *       is not activated has no inbox; nothing is posted.</li>
 *   <li><b>An e-mail</b> to the customer's contact address with the link ({@link SampleRoundEmailComposer}), sent once,
 *       logged and retried by the machinery every customer message uses ({@link CustomerEmailDelivery},
 *       {@link CustomerEmailRetry}); its own switch, {@code stockflow.notification.email.customer.sample-enabled}.</li>
 * </ol>
 *
 * <p>The approval card in the chat is the chat module's, from the same {@link SampleRoundChanged}. An answer the
 * customer gave themselves tells them nothing. The notice names the production order's code and the round only - no
 * text anyone typed. The notice first: a mail attempt worth retrying throws to keep the publication, and the bell must
 * not wait for the mail provider. {@code @Async @TransactionalEventListener}, not {@code @ApplicationModuleListener},
 * for the reason {@link OrderNotificationListener} gives: no transaction held across the call to the mail provider.
 * The handlers are public so the proxy advises them.</p>
 */
@Component
class SampleRoundNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(SampleRoundNotificationListener.class);

    static final String CATEGORY = "PRINT_SAMPLE";
    static final String SOURCE_TYPE = "PRINT_SAMPLE_ROUND";

    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final SampleRoundEmailComposer composer;
    private final CustomerEmailDelivery delivery;

    SampleRoundNotificationListener(CustomerDirectory customers, Inbox inbox, SampleRoundEmailComposer composer,
                                    CustomerEmailDelivery delivery) {
        this.customers = customers;
        this.inbox = inbox;
        this.composer = composer;
        this.delivery = delivery;
    }

    @Async
    @TransactionalEventListener
    public void on(SampleRoundChanged event) {
        String key;
        String text;
        if (SampleRoundChanged.OPENED.equals(event.change())) {
            key = "opened";
            text = "inbox.sample.opened.";
        } else if (SampleRoundChanged.MEDIA_ADDED.equals(event.change())) {
            key = "media:" + (event.occurredAt() == null ? 0 : event.occurredAt().toEpochMilli());
            text = "inbox.sample.media-added.";
        } else {
            return;
        }
        tell(event.customerId(), event.roundId(), event.productionOrderCode(), event.roundNo(), key, text,
                InboxSeverity.INFO);
        composer.changed(event).ifPresent(delivery::deliver);
    }

    @Async
    @TransactionalEventListener
    public void on(SampleRoundReminderDue event) {
        tell(event.customerId(), event.roundId(), event.productionOrderCode(), event.roundNo(),
                "reminder:" + event.remindedOn(), "inbox.sample.reminder.", InboxSeverity.WARN);
        composer.reminder(event).ifPresent(delivery::deliver);
    }

    private void tell(UUID customerId, UUID roundId, String code, int roundNo, String key, String text,
                      InboxSeverity severity) {
        UUID account = customerId == null ? null : customers.portalAccount(customerId).orElse(null);
        if (account == null) {
            log.info("Print sample round {}: its customer has no portal account to tell", roundId);
            return;
        }
        int told = inbox.post(List.of(account), message(roundId, code, roundNo, key, text, severity));
        log.info("Print sample round {} ({}): customer {}", roundId, key, told == 1 ? "told" : "already told");
    }

    static InboxMessage message(UUID roundId, String code, int roundNo, String key, String text,
                                InboxSeverity severity) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        return new InboxMessage(CATEGORY, severity, texts.getString(text + "title").formatted(roundNo, code),
                texts.getString(text + "body").formatted(roundNo, code), SampleRoundEmailComposer.page(roundId),
                SOURCE_TYPE, roundId.toString(), "sample-round:%s:%s".formatted(roundId, key));
    }
}
