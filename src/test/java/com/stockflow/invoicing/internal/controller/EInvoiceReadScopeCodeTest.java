package com.stockflow.invoicing.internal.controller;

import com.stockflow.invoicing.internal.service.EInvoiceReadScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EInvoiceReadScope} spells the code that opens every customer's invoices itself, because the service layer does
 * not reach into the controllers that declare it: the two must never drift apart, or nobody would read every customer's
 * invoices (role screens C-I).
 */
class EInvoiceReadScopeCodeTest {

    @Test
    @DisplayName("the read scope asks exactly the resource the catalog declares for every customer's invoices")
    void theScopeAsksTheDeclaredResource() {
        assertThat(EInvoiceReadScope.ALL_CUSTOMERS).isEqualTo(InvoicingResources.EINVOICES_ALL_CUSTOMERS);
    }
}
