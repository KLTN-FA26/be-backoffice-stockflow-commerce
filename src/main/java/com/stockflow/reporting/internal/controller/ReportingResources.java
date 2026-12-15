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
     * The accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính"): the overview, the rows behind
     * each figure, the vehicles handed over and the contracts signed; seeded by V20270318004100.
     */
    static final String FINANCE = "reporting-finance";

    /** The warehouse floor dashboard: one person's work in one warehouse; seeded by V20270202000900. */
    static final String WAREHOUSE_FLOOR = "reporting-warehouse-floor";

    /**
     * The margin report (ADR-0021, quote rework 2026-12-15): costs and bands quotes were sent on against the prices
     * accepted, and the approvals below the floor - the Sales Manager, the Accountant and the administrator, never
     * Sales Staff. Seeded by V20270420000400; declared by {@code MarginsResourceDeclaration} until its controller exists.
     */
    static final String MARGINS = "reporting-margins";

    private ReportingResources() {
    }
}
