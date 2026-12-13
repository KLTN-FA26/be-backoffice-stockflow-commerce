package com.stockflow.product.api;

import java.util.UUID;

/**
 * A print method as another module names it: a layout document and a frozen snapshot carry its code, and a design
 * whose method went INACTIVE must choose again (design-3d-print plan §3.4).
 *
 * @param status       {@code ACTIVE} or {@code INACTIVE}
 * @param customerNote the short note shown to the customer, or null
 */
public record PrintMethodSummary(UUID id, String code, String name, String status, String customerNote,
                                 int sortOrder) {

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
