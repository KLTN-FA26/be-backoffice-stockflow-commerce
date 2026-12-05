package com.stockflow.product.internal.domain;

import com.stockflow.contracts.CatalogListingChanged;
import com.stockflow.contracts.ProductDiscontinued;
import com.stockflow.common.domain.DomainEvent;

import java.time.Instant;
import java.util.UUID;

/**
 * Envelope giving {@code contracts} records the id and timestamp {@link DomainEvent} requires.
 * Same pattern as {@code OrderEvent}/{@code StockEvent} — see their javadoc for why the contract
 * records cannot implement the interface themselves.
 */
public sealed interface ProductEvent extends DomainEvent {

    Object payload();

    record Discontinued(UUID eventId, Instant occurredAt, ProductDiscontinued payload)
            implements ProductEvent {

        public Discontinued(ProductDiscontinued payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.productId().toString();
        }
    }

    /** A change the catalog must look at again: the product was published or unpublished. */
    record CatalogChanged(UUID eventId, Instant occurredAt, CatalogListingChanged payload) implements ProductEvent {

        public CatalogChanged(CatalogListingChanged payload) {
            this(UUID.randomUUID(), Instant.now(), payload);
        }

        @Override
        public String aggregateId() {
            return payload.productId().toString();
        }
    }
}
