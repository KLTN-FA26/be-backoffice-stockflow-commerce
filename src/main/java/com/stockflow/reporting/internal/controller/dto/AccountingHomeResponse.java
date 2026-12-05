package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.reporting.internal.service.AccountingReportService;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.util.List;

/**
 * The accountant's cash-flow home (K6). Its receivables buckets are the totals of {@code /reports/receivables}, in the
 * same response type ({@link ReceivablesReportResponse.Totals}), so the two screens show the same columns and the
 * OpenAPI document has one {@code ReceivableTotals} schema, not two types under that name.
 */
@Schema(name = "AccountingHome", description = "Cash flow of a period and today's receivables buckets")
public record AccountingHomeResponse(
        LocalDate from,
        LocalDate to,
        @Schema(description = "The business day the buckets are of: always today") LocalDate asOf,
        List<AccountingReportService.CashFlow> cashFlow,
        @Schema(description = "The totals of the receivables report today, one per currency")
        List<ReceivablesReportResponse.Totals> overdueBuckets,
        List<String> notes) {
}
