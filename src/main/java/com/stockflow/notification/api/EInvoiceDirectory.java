package com.stockflow.notification.api;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * An issued e-invoice as its buyer is sent it: asked by notification when it delivers {@code EInvoiceIssued},
 * <b>implemented by the invoicing module</b> (WF-05 E5).
 *
 * <p>The event carries ids and codes only - it is stored in {@code event_publication}, where neither the buyer's
 * address nor the code an invoice is looked up by belongs ({@code verify.py} check 16b) - and notification depends on
 * no business module. So the dependency is inverted, as {@link CustomerDirectory} and {@link ProductionOrderDirectory}
 * are: notification declares what it needs, invoicing provides it. A module test that boots notification without
 * invoicing mocks this interface.</p>
 */
public interface EInvoiceDirectory {

    /**
     * The invoice as the message to its buyer words it, addressed to the invoice e-mail the invoice names - or, issued
     * without one, to the customer's invoice e-mail as it is now (audit r2 M-1: one recorded since is used); empty when
     * there is no such invoice, it was never issued, or it is not sent to the buyer (its signature does not hold). One
     * read of the invoice, no file.
     */
    Optional<EInvoiceMail> mail(UUID einvoiceId);

    /**
     * As {@link #mail}, for the invoice sent again at staff's request ({@code EInvoiceMailRequested}): addressed to the
     * customer's invoice e-mail as it is now - the one Sales just recorded or corrected - and only if it has none, to
     * the one the invoice names.
     */
    Optional<EInvoiceMail> mailAgain(UUID einvoiceId);

    /**
     * The invoice's PDF and XML as stored when it was issued, in that order - the same bytes on every call, which a
     * retry under the provider's idempotency key depends on. Empty when there is no such issued invoice.
     *
     * @throws RuntimeException when the file store does not answer: an outage, and the caller tries again later
     */
    List<EInvoiceMail.File> files(UUID einvoiceId);

    /**
     * A 04/SS-HĐĐT notice of a wrong buyer name or address as the message to the buyer words it; empty when there is
     * no such notice, it is of another kind, or its invoice was never issued. One read of the notice and its invoice.
     */
    Optional<EInvoiceErrorNoticeMail> errorNotice(UUID noticeId);

    /**
     * Of {@code userIds}, the staff who may read the invoice today, as its screens decide it (role screens C-I): a
     * holder of {@code einvoices-all-customers:READ}, or one who acts for the invoice's customer. A notice naming the
     * invoice goes only to them (review question 6): the others get 404 opening it. None for no such invoice.
     */
    Set<UUID> readers(UUID einvoiceId, Collection<UUID> userIds);
}
