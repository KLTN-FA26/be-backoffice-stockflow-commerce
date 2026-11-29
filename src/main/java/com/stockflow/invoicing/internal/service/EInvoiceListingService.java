package com.stockflow.invoicing.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.invoicing.api.EInvoiceListing;
import com.stockflow.invoicing.internal.repository.EInvoiceListingAdapter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * {@link EInvoiceListing} for the caller of the request: the invoices {@link EInvoiceReadScope} lets them read, as the
 * screen ({@code GET /api/v1/einvoices}) lists them (role screens C-I, I-3). The assistant's tools and its work queue ask
 * through this interface on a user's behalf, and the interface takes no user, so the caller is read from the security
 * context - a Sales question about invoices must not answer with another salesperson's customers, which the screen
 * hides.
 *
 * <p>With no user in the context nothing is listed: the narrow answer, never every customer's.</p>
 */
@Service
@Transactional(readOnly = true)
public class EInvoiceListingService implements EInvoiceListing {

    private final EInvoiceListingAdapter listing;
    private final EInvoiceReadScope scope;
    private final CurrentUserProvider currentUsers;

    EInvoiceListingService(EInvoiceListingAdapter listing, EInvoiceReadScope scope, CurrentUserProvider currentUsers) {
        this.listing = listing;
        this.scope = scope;
        this.currentUsers = currentUsers;
    }

    @Override
    public PageResponse<EInvoiceRow> einvoices(Filter filter, Instant now, int limit) {
        EInvoiceReadScope.Customers customers = scope.listable(currentUsers.current().orElse(null), false);
        if (customers.none()) {
            // Nobody to list for: an empty page without asking the database - after the same checks, so a bad
            // argument is refused alike for every reader.
            EInvoiceListingAdapter.check(filter, limit);
            return PageResponse.of(List.of(), 0, limit, 0);
        }
        return listing.einvoices(filter, now, limit, customers.restriction());
    }
}
