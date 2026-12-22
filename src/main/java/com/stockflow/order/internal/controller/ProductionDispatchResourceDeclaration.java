package com.stockflow.order.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code production-dispatch} (V20270130000100): a production order's slip, the dossier of
 * its lines and who its producer is ({@code GET /api/v1/production-orders/{id}/slip}, {@code /lines/{lineId}/dossier}). The Production
 * Coordinator, the Sales Manager, the warehouse manager and the administrator - everyone who reads production orders
 * except Sales: which producer prints a customer's goods is the business's own affair (B6), and the warehouse manager
 * uses the slip to expect the goods (QUYET-DINH F4). Declared apart because the production order controllers declare
 * {@code production-orders}, which Sales keep for the progress of their customers' orders.
 */
@PermissionResource(code = OrderResources.PRODUCTION_DISPATCH, group = "Production",
        label = "Production order slip, dossier and producer details", route = "/production-orders",
        apiPath = "/api/v1/production-orders/{id}/slip", actions = {Action.READ})
final class ProductionDispatchResourceDeclaration {
    private ProductionDispatchResourceDeclaration() { }
}
