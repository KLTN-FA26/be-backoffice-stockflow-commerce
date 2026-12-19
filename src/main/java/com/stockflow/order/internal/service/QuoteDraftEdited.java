package com.stockflow.order.internal.service;

import java.util.Objects;
import java.util.UUID;

/**
 * Sales saved the lines of a draft quote (SOAT-CODE-3 #2). Its one listener, which followed the per-SKU cost requests
 * a draft had asked for, went with them (quote rework 18/12, D17): nothing listens now, and the quote lane removes it
 * with its publication.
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
