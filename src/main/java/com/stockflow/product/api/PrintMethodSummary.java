package com.stockflow.product.api;

import java.util.UUID;

/**
 * A print method as another module names it: a layout document and a frozen snapshot carry its code, and a design
 * whose method went INACTIVE must choose again (design-3d-print plan §3.4).
 *
 * @param status       {@code ACTIVE} or {@code INACTIVE}
 * @param customerNote     the short note shown to the customer, or null
 * @param minOrderQuantity the method's default minimum order quantity in pieces, or null when not declared; shown,
 *                         never priced or enforced. A producer may state its own (order module)
 * @param leadTimeDays     the method's default lead time in working days, or null when not declared; shown only
 */
public record PrintMethodSummary(UUID id, String code, String name, String status, String customerNote,
                                 int sortOrder, Integer minOrderQuantity, Integer leadTimeDays) {

    /** A method that declares neither figure. */
    public PrintMethodSummary(UUID id, String code, String name, String status, String customerNote, int sortOrder) {
        this(id, code, name, status, customerNote, sortOrder, null, null);
    }

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
