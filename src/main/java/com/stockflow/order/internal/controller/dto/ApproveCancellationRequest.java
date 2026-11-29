package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/** Approve a cancellation request; the order is cancelled with it. */
public record ApproveCancellationRequest(

        @Schema(description = "Share of the money received kept for work already done, 0-100; default 0", example = "0")
        @DecimalMin(value = "0.0", message = "retainedPercent is at least 0")
        @DecimalMax(value = "100.0", message = "retainedPercent is at most 100")
        BigDecimal retainedPercent,

        @Size(max = 1000, message = "note is at most 1000 characters")
        String note,

        @Schema(description = "Instead of retainedPercent: an amount agreed with the customer (decision Q2)")
        @jakarta.validation.Valid
        CancellationFeeRequest agreedFee,

        @io.swagger.v3.oas.annotations.media.Schema(description = "Who bears the fee (D46, D50): CUSTOMER or "
                + "COMPANY, no default - required whenever a fee is given (an agreedFee, or a retainedPercent above "
                + "0): 400 CANCELLATION_FEE_BEARER_REQUIRED; given without a fee, or COMPANY with a retainedPercent: "
                + "400 VALIDATION_FAILED. COMPANY: the customer pays nothing and is refunded as if no fee was kept; the "
                + "agreed amount, reason and detail are kept as the company's cost",
                allowableValues = {"CUSTOMER", "COMPANY"}, nullable = true)
        com.stockflow.order.api.FeeBearer feeBearer
) {
}
