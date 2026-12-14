package com.stockflow.fulfillment.internal.controller.dto;

import java.util.UUID;

/** The driver on a trip (XR-2): the account, and the name and phone as copied at the assignment (q2). */
public record AssignedDriverResponse(UUID userId, String name, String phone) {
}
