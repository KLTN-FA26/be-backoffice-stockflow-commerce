package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A payment receipt the accountant records from the bank statement (4B-6, kltn-docs 15 §4.2 step 6): one statement
 * line, the installments it pays and how much of each. The receipt is the sum of its lines.
 */
@Schema(description = "Record a payment receipt against installments")
public record RecordReceiptRequest(
        @NotNull(message = "customerId is required") UUID customerId,
        @Schema(description = "BANK: the bank statement reference, required, one live receipt each (BR-03). OFFSET: "
                + "left out", example = "FT26313123456", nullable = true)
        @Size(max = 100, message = "reference is at most 100 characters")
        @Pattern(regexp = "[\\p{L}\\p{N} ._/:#-]+", message = "reference has letters, digits, spaces and . _ / : # - only")
        String reference,
        @Schema(description = "BANK: required, not after today in Vietnam (checked by the service: the server runs in "
                + "UTC). OFFSET: left out, or today - an offset is received the day it is recorded", nullable = true)
        LocalDate receivedOn,
        @Size(max = 500, message = "note is at most 500 characters") String note,
        @NotEmpty(message = "a receipt pays at least one installment")
        @Size(max = 100, message = "at most 100 lines")
        List<@Valid @NotNull(message = "a line is required") Line> lines,
        @Schema(description = "P8 (15 §4.2 step 6c): BANK (the default) or OFFSET - paid out of a customer credit, one "
                + "line, an installment of another order of the customer than the credit came from",
                allowableValues = {"BANK", "OFFSET"}, nullable = true)
        String kind,
        @Schema(description = "OFFSET: the customer credit to use; required then, left out for BANK", nullable = true)
        java.util.UUID customerCreditId
) {

    /** A bank receipt, as before P8. */
    public RecordReceiptRequest(UUID customerId, String reference, LocalDate receivedOn, String note,
                                List<Line> lines) {
        this(customerId, reference, receivedOn, note, lines, null, null);
    }

    /** Whether it asks for an offset receipt. */
    public boolean offset() {
        return "OFFSET".equalsIgnoreCase(kind == null ? "" : kind.strip());
    }

    /** One installment and the money paid to it. */
    public record Line(
            @NotNull(message = "installmentId is required") UUID installmentId,
            @NotNull(message = "amount is required")
            @DecimalMin(value = "1", message = "amount is at least 1")
            @Digits(integer = 15, fraction = 0, message = "amount is a whole number of dong")
            BigDecimal amount
    ) {
    }
}
