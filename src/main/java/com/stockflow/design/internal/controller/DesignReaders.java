package com.stockflow.design.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.internal.domain.DesignReadRights;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.stereotype.Component;

/**
 * What the caller may read beyond their own designs (plan D7): a reviewer reads a design waiting for review, whoever
 * reads quote requests reads a design one is open on while it waits or once it is approved, and whoever reads the
 * Sales review reads the designs of the customers they act for (design-3d-print plan §11) - the scope the Sales queue
 * and a round's screen use ({@code DesignSalesReviewService}): every customer for a holder of the "all customers"
 * reach, else those owned or covered today.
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
        if (!user.can(DesignResources.SALES_REVIEWS, Action.READ)) {
            return new DesignReadRights(reviewer, quotes);
        }
        return new DesignReadRights(reviewer, quotes, new LazyReach(reach, user.userId()));
    }

    /** {@code SalesReach} of one user, asked on first use and kept for the rest of the request. */
    private static final class LazyReach implements Predicate<UUID> {
        private final SalesReach reach;
        private final UUID userId;
        private SalesReach.Reach found;

        LazyReach(SalesReach reach, UUID userId) {
            this.reach = reach;
            this.userId = userId;
        }

        @Override
        public boolean test(UUID customerId) {
            if (found == null) {
                found = reach.reachOf(userId, null);
            }
            return found.everyCustomer() || found.responsible().contains(customerId);
        }
    }
}
