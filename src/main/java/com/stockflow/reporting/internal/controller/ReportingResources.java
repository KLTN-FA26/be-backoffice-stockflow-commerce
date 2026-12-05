package com.stockflow.reporting.internal.controller;

/** The permission resources of this module's endpoints. */
final class ReportingResources {

    /** The sales dashboard (SCRUM-344); seeded by V20260903000100. */
    static final String REPORTS = "reporting-reports";
    /** Receivables per customer, aged by due date (2026-11-14 plan, BE2-B); seeded by V20261126000100. */
    static final String RECEIVABLES = "reporting-receivables";
    /** Stock in, out and on hand per SKU and warehouse (2026-11-14 plan, BE2-C); seeded by V20261126000100. */
    static final String STOCK_SUMMARY = "reporting-stock-summary";
    /**
     * The K6/K7 accounting reports: cash-flow home, receipts book, customer ledger, ageing (owner decision 2026-12-05:
     * the accountant and the Sales Manager, not Sales staff, who keep {@link #RECEIVABLES}); seeded by V20270318000400.
     */
    static final String ACCOUNTING = "reporting-accounting";

    /**
     * The freight P&L (VC-15; owner decision 2026-12-04): the period report here and one order's freight margin in the
     * order module ({@code OrderResources.FREIGHT_PNL}); seeded by V20270204000130.
     */
    static final String FREIGHT_PNL = "reporting-freight-pnl";

    /** The warehouse floor dashboard: one person's work in one warehouse; seeded by V20270202000900. */
    static final String WAREHOUSE_FLOOR = "reporting-warehouse-floor";

    private ReportingResources() {
    }
}
