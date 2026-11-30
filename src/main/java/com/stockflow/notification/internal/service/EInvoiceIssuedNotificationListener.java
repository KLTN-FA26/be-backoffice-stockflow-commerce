package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.EInvoiceIssued;
import com.stockflow.contracts.EInvoiceMailRequested;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.EInvoiceDirectory;
import com.stockflow.notification.api.EInvoiceMail;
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
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

/**
 * Tells the buyer that an e-invoice was issued (WF-05 E5; plan §1.4 "Phát hành xong thì gửi email cho người mua kèm PDF,
 * XML và mã tra cứu"), two ways:
 *
 * <ol>
 *   <li><b>On the portal, always.</b> A notice in the portal account's inbox that the invoice is there to read and
 *       download. This does not depend on e-mail: with e-invoice e-mail switched off
 *       ({@code stockflow.notification.email.customer.einvoice-enabled}, {@code EINVOICE_EMAIL_ENABLED}) it is how the
 *       buyer learns of the invoice, and the invoice itself is on the portal either way. One notice per invoice
 *       ({@code einvoice-issued:<id>}). A customer whose portal account is not activated has no inbox; nothing is
 *       posted, and the invoice is on the portal the day it signs in.</li>
 *   <li><b>By e-mail, when e-invoice e-mail is on</b> - its own switch, on unless configured otherwise, apart from the
 *       order mail's - to the address the invoice names, with the PDF and the XML attached
 *       ({@link EInvoiceEmailComposer}). Sent once, logged and retried by the machinery every customer message uses
 *       ({@link CustomerEmailDelivery}, {@link CustomerEmailRetry}); switched off, it is recorded as skipped
 *       ({@code EINVOICE_EMAIL_DISABLED}).</li>
 * </ol>
 *
 * <p><b>Issued without a buyer e-mail</b> (HĐ-8; WF-05 Q-22 BR-06): a missing e-mail no longer holds an invoice back -
 * it is not invoice content (NĐ 254/2026/NĐ-CP Điều 10 khoản 1) and the invoice goes out on its day - so the mail has
 * nowhere to go and is recorded as skipped - unless Sales recorded the customer's invoice e-mail meanwhile, which it then
 * goes to ({@code EInvoiceDirectory#mail}). The holders of {@value #EMAIL_MISSING_AUDIENCE} - those who may send the
 * invoice on (Sales, the Sales Manager, the accountant, the administrator; QUYET-DINH F1) - are told in their inbox
 * (once per invoice, {@code einvoice-buyer-email-missing:<id>}) to have the e-mail recorded and send the invoice on -
 * the latter is {@code EInvoiceMailRequested}, handled here too (audit r2 M-1); the buyer still has it on the portal.
 * Of those holders, only who may read the invoice ({@link EInvoiceDirectory#readers}: every customer's invoices, or
 * one who acts for its customer today - review question 6): the notice names the invoice and its order, which another
 * salesperson's customer has not shared with them.
 * The audience is the resend permission, not the legal profile's: a notice asks its reader to act, and since the
 * accountant stopped correcting legal profiles (V20270130000100) the two have different holders - the accountant
 * still resends.</p>
 *
 * <p>The notice first: an e-mail attempt worth retrying throws to keep the publication for the retry, and the buyer
 * must not wait for a mail provider to come back before the portal says anything. A redelivery posts nothing twice and
 * sends nothing twice.</p>
 *
 * <p>{@code @Async @TransactionalEventListener}, not {@code @ApplicationModuleListener}, for the reason
 * {@link OrderNotificationListener} gives: no transaction is held across the call to the mail provider. The handler is
 * public so the proxy advises it.</p>
 */
@Component
class EInvoiceIssuedNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(EInvoiceIssuedNotificationListener.class);

    static final String CATEGORY = "EINVOICE_ISSUED";
    static final String SOURCE_TYPE = "EINVOICE";
    static final String EMAIL_MISSING_CATEGORY = "EINVOICE_BUYER_EMAIL_MISSING";
    /**
     * Who is told: whoever may send the invoice on once the e-mail is there ({@code POST /einvoices/{id}/email}). Its own
     * permission (QUYET-DINH F1), no longer the legal profile's audience of {@link EInvoiceBuyerIncompleteNotificationListener}.
     */
    static final String EMAIL_MISSING_AUDIENCE = "einvoice-mails:UPDATE";

    private final CustomerDirectory customers;
    private final Inbox inbox;
    private final EInvoiceEmailComposer composer;
    private final CustomerEmailDelivery delivery;
    private final EInvoiceDirectory einvoices;
    private final StaffDirectory staff;

    EInvoiceIssuedNotificationListener(CustomerDirectory customers, Inbox inbox, EInvoiceEmailComposer composer,
                                       CustomerEmailDelivery delivery, EInvoiceDirectory einvoices,
                                       StaffDirectory staff) {
        this.customers = customers;
        this.inbox = inbox;
        this.composer = composer;
        this.delivery = delivery;
        this.einvoices = einvoices;
        this.staff = staff;
    }

    @Async
    @TransactionalEventListener
    public void on(EInvoiceIssued event) {
        UUID account = event.customerId() == null ? null : customers.portalAccount(event.customerId()).orElse(null);
        if (account == null) {
            log.info("E-invoice {} issued; its customer has no portal account to tell", LogSafe.text(event.code()));
        } else {
            int told = inbox.post(List.of(account), message(event));
            log.info("E-invoice {} issued: customer {} on the portal", LogSafe.text(event.code()),
                    told == 1 ? "told" : "already told");
        }
        tellSalesIfNoEmail(event);
        composer.issued(event).ifPresent(delivery::deliver);
    }

    /**
     * The invoice e-mailed again at staff's request (audit r2 M-1; HĐ-8: Sales recorded the e-mail and sends it on) -
     * by e-mail only: the portal told the buyer when it was issued. Delivered, logged and retried as the first
     * ({@link CustomerEmailDelivery}, {@link CustomerEmailRetry}); a redelivery sends nothing twice. Asynchronous after
     * the request commits, for the reason the class gives.
     */
    @Async
    @TransactionalEventListener
    public void on(EInvoiceMailRequested event) {
        composer.resent(event).ifPresent(delivery::deliver);
    }

    /** Before the mail is handed over: a mail attempt kept for the retry throws, and staff must hear either way. */
    private void tellSalesIfNoEmail(EInvoiceIssued event) {
        Optional<EInvoiceMail> mail = einvoices.mail(event.einvoiceId());
        if (mail.isEmpty() || mail.get().recipientEmail() != null && !mail.get().recipientEmail().isBlank()) {
            return;
        }
        List<UUID> holders = staff.activeHolders(EMAIL_MISSING_AUDIENCE, null).stream().map(StaffContact::userId)
                .filter(Objects::nonNull).toList();
        // Only who may open the invoice (review question 6): a salesperson of another customer would be named an
        // invoice they get 404 for - the role screens' read scope (C-I) is the audience's second half.
        Set<UUID> readers = holders.isEmpty() ? Set.of() : einvoices.readers(event.einvoiceId(), holders);
        List<UUID> recipients = holders.stream().filter(readers::contains).toList();
        if (recipients.isEmpty()) {
            log.warn("E-invoice {} was issued without a buyer e-mail and nobody who may read it may send it on",
                    LogSafe.text(event.code()));
            return;
        }
        int told = inbox.post(recipients, emailMissing(event));
        log.info("E-invoice {} was issued without a buyer e-mail: {} recipient(s), {} newly told",
                LogSafe.text(event.code()), recipients.size(), told);
    }

    /**
     * System text only: the invoice's code and the order's number. It links to the customer's profile, where the
     * e-mail is recorded, and names the invoice as its source (audit r2 M-1): the notice is where the reader finds the
     * invoice to send on ({@code POST /api/v1/einvoices/{sourceId}/email}) without searching the invoice list.
     *
     * <p>Audit r3 EINV-6: the back office's page of a customer is {@code /admin/customers/{id}}, and it follows only a
     * link under {@code /admin} or one of the sections the API writes relative to it ({@code /invoicing},
     * {@code /payment}, {@code /production}); {@code /customers/{id}} was refused there and the notice led nowhere.
     * Without a customer it names the invoice's own page, {@code /invoicing/einvoices/{id}} - {@code /einvoices/{id}}
     * is the customer portal's.</p>
     */
    static InboxMessage emailMissing(EInvoiceIssued event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        return new InboxMessage(EMAIL_MISSING_CATEGORY, InboxSeverity.WARN,
                texts.getString("inbox.einvoice.buyer-email-missing.title").formatted(event.orderNumber()),
                texts.getString("inbox.einvoice.buyer-email-missing.body").formatted(event.code(),
                        event.orderNumber()),
                event.customerId() == null ? "/invoicing/einvoices/" + event.einvoiceId()
                        : "/admin/customers/" + event.customerId(),
                SOURCE_TYPE, event.einvoiceId().toString(), "einvoice-buyer-email-missing:" + event.einvoiceId());
    }

    /** System text only: the order's number. The invoice's number and amounts are read on the portal page. */
    static InboxMessage message(EInvoiceIssued event) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.einvoice.issued.title").formatted(event.orderNumber()),
                texts.getString("inbox.einvoice.issued.body").formatted(event.orderNumber()),
                "/einvoices/" + event.einvoiceId(), SOURCE_TYPE, event.einvoiceId().toString(),
                "einvoice-issued:" + event.einvoiceId());
    }
}
