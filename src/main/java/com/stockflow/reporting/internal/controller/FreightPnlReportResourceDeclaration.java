package com.stockflow.reporting.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code reporting-freight-pnl} (VC-15; HOP-DONG-API §3.5; V20270204000130): the shipping fee
 * charged against the vehicles booked, per order - the Sales Manager, the Accountant and the administrator (O-17).
 * Declared on its own so that the grants, the declaration and the guards can land in separate changes: the catalog must
 * know every code the migration seeds before the report's controller exists.
 */
@PermissionResource(code = ReportingResources.FREIGHT_PNL, group = "Reports", label = "Freight P&L",
        route = "/admin/reports/freight-pnl", apiPath = "/api/v1/reports/freight-pnl",
        actions = {Action.VIEW_PAGE, Action.READ})
final class FreightPnlReportResourceDeclaration {
    private FreightPnlReportResourceDeclaration() { }
}
