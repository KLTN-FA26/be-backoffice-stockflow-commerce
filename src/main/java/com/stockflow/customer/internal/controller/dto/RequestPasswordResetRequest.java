package com.stockflow.customer.internal.controller.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The address a customer signs in with, to send a reset link to. Its shape is checked; whether it exists never is. */
public record RequestPasswordResetRequest(@NotBlank @Email @Size(max = 254) String email) {
}
