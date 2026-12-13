package com.stockflow.design.internal.domain;

import java.util.UUID;
import java.util.function.Predicate;

/**
 * What lets someone read a customer's design that is not their own (kltn-docs 12 BR-03, B38; plan D7). The owner needs
 * none of it.
 *
 * @param reviewer   holds the right to review designs: reads a customer's design while it waits for review
 * @param quotes     holds the right to read quote requests: reads a customer's design waiting for review or approved,
 *                   while a quote request on it is open - the sales staff answering that request, read-only
 * @param salesReach null without the right to read the Sales review (design-3d-print plan §11); else which customers
 *                   the holder acts for, as the Sales queue scopes a round ({@code customer :: api SalesReach}: every
 *                   customer for a Sales Manager, else those they own or cover today). Within it they read a design
 *                   while it waits for Sales or the coordinator, and once approved through the Sales step, read-only.
 *                   Reading by id is scoped the same as the queue: an id from another salesperson's customer is
 *                   answered as if it did not exist
 */
public record DesignReadRights(boolean reviewer, boolean quotes, Predicate<UUID> salesReach) {

    /** Nothing beyond what an owner has. */
    public static final DesignReadRights NONE = new DesignReadRights(false, false, null);

    /** Without the Sales review's right. */
    public DesignReadRights(boolean reviewer, boolean quotes) {
        this(reviewer, quotes, null);
    }

    /** Whether the holder reads the Sales review at all. */
    public boolean sales() {
        return salesReach != null;
    }

    /** Whether the holder reads the Sales review of {@code customerId}'s designs; false for no customer. */
    public boolean salesFor(UUID customerId) {
        return salesReach != null && customerId != null && salesReach.test(customerId);
    }
}
