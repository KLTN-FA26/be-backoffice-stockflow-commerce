package com.stockflow.customer.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code customer-status} (V20261022000200): activating, suspending and closing a customer
 * account, {@code POST /api/v1/customers/{customerId}/status}: the Sales Manager's and the administrator's. Its own
 * resource because the customer resource's grants are held by Sales, who do not change a customer's status; the
 * {@code customer-customers:APPROVE} it was split from guarded nothing else and was retired (V20270130000100).
 */
@PermissionResource(code = CustomerResources.STATUS, group = "Customer", label = "Customer status (activate, suspend)",
        route = "/admin/customers", apiPath = "/api/v1/customers/{customerId}/status", actions = {Action.APPROVE})
final class CustomerStatusResourceDeclaration {
    private CustomerStatusResourceDeclaration() { }
}
