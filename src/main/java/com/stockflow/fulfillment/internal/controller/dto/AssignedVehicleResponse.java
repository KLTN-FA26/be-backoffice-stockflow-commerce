package com.stockflow.fulfillment.internal.controller.dto;

import java.util.UUID;

/** The company's vehicle on a trip (XR-2), its plate as copied at the assignment (q2). */
public record AssignedVehicleResponse(UUID vehicleId, String plate) {
}
