package com.stockflow.design.internal.domain;

import java.util.UUID;

/**
 * What lets someone read a customer's design that is not their own (kltn-docs 12 BR-03, B38; plan D7). The owner needs
 * none of it.
 *
 * @param reviewer    holds the right to review designs: reads a customer's design while it waits for review
 * @param quotes      holds the right to read quote requests: reads a customer's design waiting for review or approved,
 *                    while a quote request on it is open - the sales staff answering that request, read-only - and
 *                    only for a customer they may act for ({@link Reach#mayActFor}, owner item 4)
 * @param salesReview holds the right to read the Sales review (design-3d-print plan §11): for a customer they answer
 *                    for ({@link Reach#responsibleFor}, the Sales queue's scope) they read a design while it waits for
 *                    Sales or the coordinator, and once approved, read-only
 * @param reach       whom the holder acts for ({@code customer :: api SalesReach}); null when neither Sales right is
 *                    held. Reading by id is scoped like the lists: an id from another salesperson's customer is
 *                    answered as if it did not exist
 */
public record DesignReadRights(boolean reviewer, boolean quotes, boolean salesReview, Reach reach) {

    /** Nothing beyond what an owner has. */
    public static final DesignReadRights NONE = new DesignReadRights(false, false, false, null);

    /**
     * Whom a staff member acts for, as {@code SalesReach.Reach} says it. Two answers, because the two Sales reads are
     * scoped as their lists are: the Sales queue shows the customers one answers for (owned or covered, every customer
     * for a manager), while a quote request may be answered for any customer one may act for - also one with no
     * working owner, whom anyone may serve (BR-S12).
     */
    public interface Reach {

        /** Owned or covered today, or every customer for a manager. */
        boolean responsibleFor(UUID customerId);

        /** {@link #responsibleFor} or a customer with no working owner. */
        boolean mayActFor(UUID customerId);

        /** Every customer, both ways: a manager's reach, or a test's. */
        static Reach everyCustomer() {
            return of(customer -> true, customer -> true);
        }

        /** Exactly {@code customers}, both ways. */
        static Reach only(java.util.Set<UUID> customers) {
            return of(customers::contains, customers::contains);
        }

        static Reach of(java.util.function.Predicate<UUID> responsible, java.util.function.Predicate<UUID> acting) {
            return new Reach() {
                @Override
                public boolean responsibleFor(UUID customerId) {
                    return responsible.test(customerId);
                }

                @Override
                public boolean mayActFor(UUID customerId) {
                    return acting.test(customerId);
                }
            };
        }
    }

    /** A reviewer only: neither Sales right. */
    public static DesignReadRights reviewerOnly() {
        return new DesignReadRights(true, false, false, null);
    }

    /** Whether the holder reads the Sales review at all. */
    public boolean sales() {
        return salesReview;
    }

    /** Whether the holder reads the Sales review of {@code customerId}'s designs; false for no customer. */
    public boolean salesFor(UUID customerId) {
        return salesReview && reach != null && customerId != null && reach.responsibleFor(customerId);
    }

    /** Whether the holder reads a quote request about {@code customerId}'s designs; false for no customer. */
    public boolean quotesFor(UUID customerId) {
        return quotes && reach != null && customerId != null && reach.mayActFor(customerId);
    }
}
