package com.stockflow.invoicing.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code einvoices-all-customers} (V20270130000100): reading the e-invoices of every customer,
 * and the period register, rather than only those of the customers the reader acts for. Not an action of
 * {@code einvoices} because the action set is closed ({@link Action}) and the back office parses it; a resource of its
 * own is how a reach is granted here. {@link InvoicingResources#EINVOICES_ALL_CUSTOMERS} says who holds it.
 */
@PermissionResource(code = InvoicingResources.EINVOICES_ALL_CUSTOMERS, group = "Invoicing",
        label = "E-invoices of every customer", route = "/invoicing/einvoices", apiPath = "/api/v1/einvoices",
        actions = {Action.READ})
final class EInvoicesAllCustomersResourceDeclaration {
    private EInvoicesAllCustomersResourceDeclaration() { }
}
