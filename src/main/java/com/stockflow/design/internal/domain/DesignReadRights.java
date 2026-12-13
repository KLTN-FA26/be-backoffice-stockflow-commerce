package com.stockflow.design.internal.domain;

/**
 * What lets someone read a customer's design that is not their own (kltn-docs 12 BR-03, B38; plan D7). The owner needs
 * none of it.
 *
 * @param reviewer holds the right to review designs: reads a customer's design while it waits for review
 * @param quotes   holds the right to read quote requests: reads a customer's design waiting for review or approved,
 *                 while a quote request on it is open - the sales staff answering that request, read-only
 * @param sales    holds the right to read the Sales review (design-3d-print plan §11): reads a customer's design while it
 *                 waits for Sales or for the coordinator, read-only. Which customers' designs a salesperson works on is
 *                 the Sales queue's own scope; reading one by its id, as its files are read, is not scoped further, as
 *                 {@code quotes} is not
 */
public record DesignReadRights(boolean reviewer, boolean quotes, boolean sales) {

    /** Nothing beyond what an owner has. */
    public static final DesignReadRights NONE = new DesignReadRights(false, false, false);

    /** Without the Sales review's right. */
    public DesignReadRights(boolean reviewer, boolean quotes) {
        this(reviewer, quotes, false);
    }
}
