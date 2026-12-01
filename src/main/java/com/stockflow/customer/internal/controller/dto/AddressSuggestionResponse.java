package com.stockflow.customer.internal.controller.dto;

/** One suggested address (kltn-docs 18 BR-13); {@code placeId} asks for its point when the person picks it. */
public record AddressSuggestionResponse(String placeId, String description) {
}
