package com.stockflow.assistant.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The list links carry the query keys and values the front end's list pages read, so "Xem tất cả" opens the list
 * filtered rather than whole: the order and receipt lists read {@code ?status=} as their own labels (FE
 * {@code ORDER_STATUSES}, {@code RECEIPT_STATUSES}) and drop a wire code.
 */
class WorkLinksTest {

    @Test
    @DisplayName("orders: the wire status written as the order list's label, its space percent-encoded")
    void ordersByLabel() {
        assertThat(WorkLinks.orders("ON_HOLD")).isEqualTo("/admin/orders?status=On%20Hold");
        assertThat(WorkLinks.orders("PENDING_PAYMENT")).isEqualTo("/admin/orders?status=Pending%20Payment");
        assertThat(WorkLinks.orders("AWAITING_STOCK")).isEqualTo("/admin/orders?status=Awaiting%20Stock");
    }

    @Test
    @DisplayName("goods receipts: the receipt list's label and no warehouse, which the list does not read")
    void goodsReceiptsByLabel() {
        assertThat(WorkLinks.goodsReceipts("IN_PUTAWAY")).isEqualTo("/admin/receipts?status=In%20Putaway");
    }

    @Test
    @DisplayName("a status with no list label is refused, not written as a code the list would drop")
    void unknownStatusRefused() {
        assertThatThrownBy(() -> WorkLinks.orders("SHIPPED")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkLinks.goodsReceipts("DRAFT")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("e-invoices: the whole list, which reads one status only and puts those still to issue first; "
            + "DRAFT alone would hide the REJECTED ones")
    void einvoicesWholeList() {
        assertThat(WorkLinks.einvoicesToIssue()).isEqualTo("/admin/invoicing/einvoices");
    }
}
