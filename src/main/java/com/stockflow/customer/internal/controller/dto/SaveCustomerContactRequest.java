package com.stockflow.customer.internal.controller.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * A contact person as Sales enter it. A phone or an e-mail is required (checked with the rest of the contact's rules);
 * {@code primary} asks for the primary mark. {@code version} is the one read, required when changing a contact and
 * ignored when adding one.
 */
public record SaveCustomerContactRequest(
        @NotBlank @Size(max = 200) String fullName,
        @Size(max = 100) String jobTitle,
        @Size(max = 32) String phone,
        @Email @Size(max = 320) String email,
        @Size(max = 1000) String note,
        boolean primary,
        @PositiveOrZero Long version
) {
}
