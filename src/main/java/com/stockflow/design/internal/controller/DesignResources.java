package com.stockflow.design.internal.controller;

/** Stable permission identifiers, independent of frontend routes. */
public final class DesignResources {
    public static final String DESIGNS = "design-designs";
    /** Seeded since V20260903000100; granted to SALES_STAFF by V20261017000800. */
    public static final String SNAPSHOTS = "design-snapshots";
    /**
     * Customers' quote requests over their design projects; seeded by V20261108001100, when a request was on a single
     * design (removed 2026-12-01). The code stayed, so the grants given since still hold.
     */
    public static final String QUOTE_REQUESTS = "design-quote-requests";
    /** Sales' pre-review of customers' designs before the coordinator (design-3d-print plan §11; V20270411000400). */
    public static final String SALES_REVIEWS = "design-sales-reviews";
    /** The studio's backgrounds and elements, kept in the back office (kltn-docs 12 §4.13; V20270422000610). */
    public static final String LIBRARY = "design-library";
    private DesignResources() { }
}
