package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.DesignProjectQuoteRequestReady;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Tells Sales of a customer's quote request on a project (kltn-docs 12 §4.11, BR-25; 16 §4.2 step 5) - the only quote
 * request there is: a quote is no longer asked on a single design. The recipients are whoever looks after the customer
 * today (00 §6, 14 §4.1 step 1 as changed on 2026-11-28; {@link SalesNotices}): its owner or the owner's cover; a
 * customer with no active owner reaches the Sales Managers only, marked "cần phân công" - the manager assigns a
 * salesperson, who then draws the quote up. No longer every holder of {@value #SALES}: a general inbox where the
 * quickest took the customer was the hole the plan closed.
 *
 * <p>A project's request may name designs not approved yet (12 BR-25): its notice says how many are, and a second one
 * tells the staff when the last is - the request can be quoted now ({@link DesignProjectQuoteRequestReady}). That
 * second notice is why a coordinator's decision on one design tells Sales nothing of its own: what Sales act on is the
 * request becoming quotable, not each design on it moving.</p>
 *
 * <p>Delivered as every staff notice ({@link StaffNotices}): in-app first, one inbox row per person per ask - asking
 * again on an open request is a new ask, with what it asks now - then e-mail best effort to the people newly told, so
 * a redelivered event tells nobody twice. System text only: SKUs and numbers, never a design's or project's name,
 * which the customer typed.</p>
 *
 * <p>Everyone told may open the request: the owner, their cover and the managers (or admins) of an unowned customer
 * are all within the reach the Sales box lists by - a holder of {@value #SALES} sees only the requests of customers they
 * may act for (owner decision 2026-12-14).</p>
 */
@Component
class DesignQuoteRequestNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(DesignQuoteRequestNotificationListener.class);

    static final String CATEGORY = "DESIGN_QUOTE_REQUEST";
    /**
     * Who answers a quote request: the permission's code stayed {@code design-quote-requests} when the per-design
     * request went, so the roles granted it did not change (DesignProjectController).
     */
    static final String SALES = "design-quote-requests:READ";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    static final String PROJECT_LINK = "/admin/design-project-quote-requests";
    static final String PROJECT_SOURCE_TYPE = "DESIGN_PROJECT";

    private final NotificationSender sender;
    private final SalesNotices sales;
    private final StaffNotices notices;

    DesignQuoteRequestNotificationListener(NotificationSender sender, SalesNotices sales, StaffNotices notices) {
        this.sender = sender;
        this.sales = sales;
        this.notices = notices;
    }

    /** One quote asked over designs of a project (kltn-docs 12 §4.11, BR-25): one notice, every line in it. */
    @ApplicationModuleListener
    public void on(DesignProjectQuoteRequested event) {
        tell(sales.audiences().ofCustomer(event.customerId()).orElse(null), message(event),
                "Project quote request " + event.requestId());
    }

    /** Every design of a project's open request is approved now (12 BR-25.2): it can be quoted. */
    @ApplicationModuleListener
    public void on(DesignProjectQuoteRequestReady event) {
        tell(sales.audiences().ofCustomer(event.customerId()).orElse(null), message(event),
                "Project quote request " + event.requestId() + " ready");
    }

    private void tell(SalesAudience audience, InboxMessage plain, String what) {
        List<StaffContact> recipients = audience == null ? List.of() : sales.contacts(audience);
        if (recipients.isEmpty()) {
            log.warn("{}: nobody looks after the customer and no manager is active; nobody was notified", what);
            return;
        }
        InboxMessage message = SalesNotices.marked(plain, audience.needsAssignment());
        int told = notices.deliver(recipients, message, emails -> sender.sendStaffNotice(emails, message,
                "staff_design_quote_request"));
        log.info("{}: {} account(s){}, {} newly told", what, recipients.size(),
                audience.needsAssignment() ? " (the customer needs an owner)" : "", told);
    }

    static InboxMessage message(DesignProjectQuoteRequested event) {
        if (event.mergeAsk()) {
            return mergeAsk(event);
        }
        ResourceBundle texts = texts();
        // A design not approved yet has no SKU of its own: it reads as waiting (BR-25).
        String pending = texts.getString("inbox.design.projectQuote.pending");
        String lines = event.lines().stream().map(line -> (line.customerSku() == null ? pending
                        : LogSafe.text(line.customerSku())) + " x" + line.cartons())
                .collect(java.util.stream.Collectors.joining(", "));
        long approved = event.lines().stream().filter(line -> line.customerSku() != null).count();
        String body = texts.getString("inbox.design.projectQuote.body").formatted(event.lines().size(), lines,
                approved);
        body += delivery(texts, event);
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts.getString("inbox.design.projectQuote.title")
                .formatted(event.lines().size()), body, PROJECT_LINK, PROJECT_SOURCE_TYPE,
                // Keyed by the ask, not the request: an open request asked again differently tells the staff what it
                // asks now; the same ask clicked twice publishes nothing the second time.
                event.projectId().toString(), "design-project-quote:%s:%d".formatted(event.requestId(),
                event.requestedAt().toEpochMilli()));
    }

    /**
     * Audit Q4: a merge ask has its own notice - it names the quote the customer asked into and says what it blocks
     * (the quote, or its order's supplementary quote, is neither sent nor approved, and the order's contract neither sent
     * nor signed, until Sales merge or decline it) - and opens that quote ({@code /admin/quotes/{id}}), where it is
     * merged or declined. Category {@code QUOTE_MERGE_ASK}, as the decision's notice. Same dedupe key shape as a request.
     */
    static InboxMessage mergeAsk(DesignProjectQuoteRequested event) {
        ResourceBundle texts = texts();
        String quote = event.mergeQuoteNumber() == null ? texts.getString("inbox.design.mergeAsk.aQuote")
                : LogSafe.text(event.mergeQuoteNumber());
        String lines = event.lines().stream().map(line -> (line.customerSku() == null
                        ? texts.getString("inbox.design.projectQuote.pending") : LogSafe.text(line.customerSku()))
                        + " x" + line.cartons())
                .collect(java.util.stream.Collectors.joining(", "));
        return new InboxMessage(QuoteAmendmentNotificationListener.MERGE_CATEGORY, InboxSeverity.WARN,
                texts.getString("inbox.design.mergeAsk.title").formatted(quote),
                texts.getString("inbox.design.mergeAsk.body").formatted(quote, lines)
                        + (event.desiredDeliveryDates() == null ? "" : delivery(texts, event)),
                "/admin/quotes/" + event.mergeQuoteId(), "QUOTE", event.mergeQuoteId().toString(),
                "design-project-quote:%s:%d".formatted(event.requestId(), event.requestedAt().toEpochMilli()));
    }

    /**
     * When the customer would like the goods, as the notice says it: every date when they want several deliveries
     * (plan 2 of 2026-12-04, section C) - a suggestion for Sales, the contract decides - else the one date; nothing when
     * they gave none. Starts with a space.
     */
    static String delivery(ResourceBundle texts, DesignProjectQuoteRequested event) {
        if (event.desiredDeliveryDates() != null && !event.desiredDeliveryDates().isEmpty()) {
            return " " + texts.getString("inbox.design.quote.deliveries").formatted(event.desiredDeliveryDates().size(),
                    event.desiredDeliveryDates().stream().map(DATE::format)
                            .collect(java.util.stream.Collectors.joining(", ")));
        }
        return event.desiredDeliveryDate() == null ? "" : " " + texts.getString("inbox.design.quote.delivery")
                .formatted(DATE.format(event.desiredDeliveryDate()));
    }

    static InboxMessage message(DesignProjectQuoteRequestReady event) {
        ResourceBundle texts = texts();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts.getString("inbox.design.projectQuote.ready.title")
                .formatted(label(event.requestId())), texts.getString("inbox.design.projectQuote.ready.body")
                .formatted(event.lines()), PROJECT_LINK, PROJECT_SOURCE_TYPE, event.projectId().toString(),
                // Once per request and moment: a redelivered event tells nobody twice; a request ready again after a
                // design was returned and approved anew is a new notice.
                "design-project-quote-ready:%s:%d".formatted(event.requestId(), event.readyAt().toEpochMilli()));
    }

    /** The short name staff read a request by: "YC-" and the first eight hex digits of its id. */
    static String label(java.util.UUID requestId) {
        return requestId.toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
