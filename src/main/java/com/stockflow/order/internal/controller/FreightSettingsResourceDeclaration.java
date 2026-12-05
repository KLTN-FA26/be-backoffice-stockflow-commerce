package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Declares {@code sales-freight-budget-settings} (V20270204000130): the shipping fee policy by distance band x m3 and
 * the warehouses' departure points, served by {@link FreightDistancePolicyController}. The resource kept its code and
 * label when the vehicle budget's contingency it was made for went (owner decision 2026-12-05), so the grants roles hold
 * stay as they are.
 *
 * <p>A marker, not a bean, as {@link QuoteShippingEstimateResourceDeclaration}: {@code PermissionCatalogValidator} scans
 * the classpath for {@code @PermissionResource}.</p>
 */
@PermissionResource(
        code = OrderResources.FREIGHT_BUDGET_SETTINGS,
        group = "Sales",
        label = "Freight budget settings",
        route = "/admin/freight-settings",
        apiPath = "/api/v1/freight-settings",
        actions = {Action.READ, Action.UPDATE})
final class FreightSettingsResourceDeclaration {

    private FreightSettingsResourceDeclaration() {
    }
}
