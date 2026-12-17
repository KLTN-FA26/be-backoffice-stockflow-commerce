package com.stockflow.order.internal.controller.dto;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/**
 * {@code POST /api/v1/quotes/requotes} (B3.1; THIET-KE k.4): draw an earlier quote or order up again - exactly one of
 * {@code fromQuoteId}, {@code fromOrderId}.
 *
 * @param requestId  the client's key: the same key answers the same draft again
 * @param customerId optional, the customer the screen shows: a source of another customer is refused
 */
public record RequoteRequest(UUID fromQuoteId, UUID fromOrderId, @NotNull UUID requestId, UUID customerId) {
}
