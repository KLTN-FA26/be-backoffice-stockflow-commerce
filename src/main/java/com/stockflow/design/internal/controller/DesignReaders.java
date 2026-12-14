package com.stockflow.design.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.internal.domain.DesignReadRights;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * What the caller may read beyond their own designs (plan D7): a reviewer reads a design waiting for review, whoever
 * reads quote requests reads a design one is open on while it waits or once it is approved, and whoever reads the
 * Sales review reads the designs of the customers they act for (design-3d-print plan §11). Both Sales rights are
 * scoped by {@code SalesReach}: the Sales review as the Sales queue and a round's screen are
 * ({@code DesignSalesReviewService}: every customer for a holder of the "all customers" reach, else those owned or
 * covered today), a quote request to the customers the reader may act for - those, and a customer with no working
 * owner (BR-S12; owner item 4).
 *
 * <p>The reach is worked out at most once per request and only when a Sales right decides the read: an owner or a
 * reviewer never pays the statements ({@code SalesReach.reachOf} is never cached, by design).</p>
 */
@Component
class DesignReaders {

    private final SalesReach reach;

    DesignReaders(SalesReach reach) {
        this.reach = reach;
    }

    DesignReadRights of(CurrentUser user) {
        if (user == null) {
            return DesignReadRights.NONE;
        }
        boolean reviewer = user.can(DesignResources.DESIGNS, Action.APPROVE);
        boolean quotes = user.can(DesignResources.QUOTE_REQUESTS, Action.READ);
        boolean salesReview = user.can(DesignResources.SALES_REVIEWS, Action.READ);
        if (!quotes && !salesReview) {
            return new DesignReadRights(reviewer, false, false, null);
        }
        return new DesignReadRights(reviewer, quotes, salesReview, new LazyReach(reach, user.userId()));
    }

    /**
     * Whose quote requests the caller reads in the Sales box ({@code GET /design-project-quote-requests}; owner decision
     * 2026-12-14): the same customers a design is read for through an open request ({@link DesignReadRights#quotesFor}),
     * as a set for the list's {@code WHERE} clause, so the page and its total are counted after the scope. Null for
     * every customer (a Sales Manager, an administrator); else those the caller may act for - owned, covered, or with
     * no working owner (BR-S12). {@code responsibleToMe} narrows it to the customers they own or cover today
     * (role screens Q-4), a subset of the first. One {@code SalesReach} read.
     */
    Set<UUID> quoteRequestCustomers(CurrentUser user, boolean responsibleToMe) {
        SalesReach.Reach found = reach.reachOf(user == null ? null : user.userId(), null);
        return responsibleToMe ? found.responsible() : quoteRequestCustomers(found);
    }

    /**
     * The one rule both quote-request reads follow, the list's set and a design's id-by-id check: every customer for an
     * "all customers" reach (null), else {@code SalesReach.Reach#actingFor} - exactly what {@code mayActFor} answers.
     */
    private static Set<UUID> quoteRequestCustomers(SalesReach.Reach found) {
        return found.everyCustomer() ? null : found.actingFor();
    }

    /** {@code SalesReach} of one user, asked on first use and kept for the rest of the request. */
    private static final class LazyReach implements DesignReadRights.Reach {
        private final SalesReach reach;
        private final UUID userId;
        private SalesReach.Reach found;

        LazyReach(SalesReach reach, UUID userId) {
            this.reach = reach;
            this.userId = userId;
        }

        private SalesReach.Reach found() {
            if (found == null) {
                found = reach.reachOf(userId, null);
            }
            return found;
        }

        @Override
        public boolean responsibleFor(UUID customerId) {
            return found().everyCustomer() || found().responsible().contains(customerId);
        }

        @Override
        public boolean mayActFor(UUID customerId) {
            Set<UUID> customers = quoteRequestCustomers(found());
            return customerId != null && (customers == null || customers.contains(customerId));
        }
    }
}
