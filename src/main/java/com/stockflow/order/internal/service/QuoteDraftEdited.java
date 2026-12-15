package com.stockflow.order.internal.service;

import java.util.Objects;
import java.util.UUID;

/**
 * Sales saved the lines of a draft quote (SOAT-CODE-3 #2): what it carries may have changed, so the pricing requests
 * asked for it are followed again ({@link CostRequestSourcesListener}) - a SKU or a carton count taken off the draft is
 * no longer anyone's reason to price it.
 *
 * <p>Internal to the order module: no other module follows a draft. Published in the edit's transaction, delivered
 * after commit (the registry retries a failed delivery); it carries the quote's id only, and the listener reads the
 * quote as it is then, so a late or repeated delivery converges.</p>
 */
public record QuoteDraftEdited(UUID quoteId) {

    public QuoteDraftEdited {
        Objects.requireNonNull(quoteId, "quoteId");
    }
}
