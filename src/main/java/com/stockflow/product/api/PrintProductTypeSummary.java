package com.stockflow.product.api;

import java.util.UUID;

/**
 * A print product type as another module names it (design-3d-print plan; {@code product.print_product_types}): the
 * order module keys layer (b) of its margin policy by it (ADR-0021) and skips a type that is not ACTIVE.
 *
 * @param shape  {@code CUP}, {@code BAG} or {@code BOX}
 * @param status {@code ACTIVE} or {@code INACTIVE}
 */
public record PrintProductTypeSummary(UUID id, String code, String name, String shape, int sortOrder, String status) {

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
