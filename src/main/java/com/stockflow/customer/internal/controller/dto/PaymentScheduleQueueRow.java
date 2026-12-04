package com.stockflow.customer.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/** One row of accounting's payment-schedule queue (role screens S-3): the customer, its Sales owner, the schedule. */
@Schema(name = "PaymentScheduleQueueRow")
public record PaymentScheduleQueueRow(
        UUID customerId,
        String customerCode,
        String customerName,
        @Schema(description = "The customer's working owner today, whether or not a cover acts; null when it has none "
                + "(unassigned, waiting for an owner, or the owner left or is no longer a salesperson)")
        UUID salesOwnerId,
        String salesOwnerName,
        PaymentScheduleResponse schedule) {
}
