package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code sales-margin-policies} (V20270420000400, ADR-0021): the margin policy - the company
 * default, the print product types' pairs, a SKU's own band, the policy settings and their history; changed by the
 * Sales Manager.
 *
 * <p>A marker, not a bean: {@code PermissionCatalogValidator} scans the classpath for {@code @PermissionResource}. The
 * resource is seeded before B2.1b builds its controller, so the role screen shows it from the start. That controller
 * guards its handlers with {@code OrderResources.MARGIN_POLICIES} and either keeps this declaration or moves the
 * annotation onto itself and deletes this class - never both, as the catalog refuses a code declared twice.</p>
 */
@PermissionResource(
        code = OrderResources.MARGIN_POLICIES,
        group = "Sales",
        label = "Margin policy",
        route = "/admin/margin-policy",
        apiPath = "/api/v1/pricing-settings/margins",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class MarginPoliciesResourceDeclaration {

    private MarginPoliciesResourceDeclaration() {
    }
}
