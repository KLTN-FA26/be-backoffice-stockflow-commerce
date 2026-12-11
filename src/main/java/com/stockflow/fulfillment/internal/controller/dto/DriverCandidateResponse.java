package com.stockflow.fulfillment.internal.controller.dto;

import java.util.UUID;

/** An ACTIVE account of the role DRIVER, assigned to the warehouse, that has no driver profile yet. */
public record DriverCandidateResponse(UUID userId, String username, String fullName) {
}
