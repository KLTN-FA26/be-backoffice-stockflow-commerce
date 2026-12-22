package com.stockflow.customer.internal.controller.dto;

import java.util.UUID;

/** One contact person; {@code version} is sent back when changing it. */
public record CustomerContactResponse(UUID contactId, UUID customerId, String fullName, String jobTitle, String phone,
                                      String email, String note, boolean primary, long version) {
}
