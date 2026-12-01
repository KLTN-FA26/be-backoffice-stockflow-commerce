package com.stockflow.customer.internal.service;

/**
 * One address Goong suggests for what the person typed (kltn-docs 18 BR-13).
 *
 * @param placeId     Goong's id, asked back for the address's point when the person picks it
 * @param description the address as Goong writes it, shown in the list
 */
public record AddressSuggestion(String placeId, String description) {
}
