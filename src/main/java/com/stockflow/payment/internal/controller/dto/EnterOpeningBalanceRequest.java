package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/** The Accountant types the bank balance at the start of a day, from the bank statement (bank ledger, rule L3). */
@Schema(description = "The company account's balance at the start of the day, as the bank statement shows it")
public record EnterOpeningBalanceRequest(
        @Schema(example = "1204500000", description = "Whole dong; may be negative for an overdraft")
        @NotNull(message = "balance is required") BigDecimal balance,
        @Schema(example = "Bank statement of 01 December") @Size(max = 500, message = "note is at most 500 characters") String note,
        @Schema(nullable = true, description = "null for a day nobody typed yet; else the version of the entry you saw "
                + "(409 OPTIMISTIC_LOCK when it is not the entry's now)") Long version
) {
}
