package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code sales-cost-sheets} (V20270420000400, ADR-0021): the unit costs of customers' SKUs by
 * carton break and the price bands worked out from them - read by the Sales Manager, the Accountant, the Production
 * Coordinator and the administrator, entered by the Accountant. Sales Staff never read it: a floor and its percent
 * give the cost away.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}. The
 * resource is seeded before B2.1 builds its controller, so the role screen shows it from the start. That controller
 * guards its handlers with {@code OrderResources.COST_SHEETS} and either keeps this declaration or moves the
 * annotation onto itself and deletes this class - never both, as the catalog refuses a code declared twice.</p>
 */
@PermissionResource(
        code = OrderResources.COST_SHEETS,
        group = "Sales",
        label = "Cost sheets and price bands",
        route = "/admin/cost-sheets",
        apiPath = "/api/v1/cost-sheets",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE})
final class CostSheetsResourceDeclaration {

    private CostSheetsResourceDeclaration() {
    }
}
