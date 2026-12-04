package com.stockflow.reporting.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.order.api.FreightPnlReport;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The freight P&L report (owner decision 2026-12-04): the figures are the order module's ({@link FreightPnlReport},
 * which works them out with the order's own freight margin); this adds who each customer is, one read for the page.
 */
@Service
public class FreightPnlReportReader {

    /**
     * @param customers the page's customers that exist, by id
     */
    public record Result(FreightPnlReport.Report report, Map<UUID, CustomerSummary> customers) {
    }

    private final FreightPnlReport pnl;
    private final CustomerSummaries customers;

    FreightPnlReportReader(FreightPnlReport pnl, CustomerSummaries customers) {
        this.pnl = pnl;
        this.customers = customers;
    }

    /**
     * @param from YYYY-MM
     * @param to   YYYY-MM, inclusive
     * @throws BusinessException 400 {@code VALIDATION_FAILED} for a month not written YYYY-MM or a period the order
     *         module refuses; 404 {@code CUSTOMER_NOT_FOUND} for an unknown customer
     */
    public Result report(String from, String to, UUID customerId, int page, int size, String sort) {
        YearMonth first = month(from, "from");
        YearMonth last = month(to, "to");
        if (customerId != null && !customers.summariesOf(List.of(customerId)).containsKey(customerId)) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND, "No customer " + customerId);
        }
        FreightPnlReport.Report report = pnl.report(first, last, customerId, page, size, sort);
        Map<UUID, CustomerSummary> named = customers.summariesOf(new LinkedHashSet<>(report.rows().items().stream()
                .map(FreightPnlReport.Row::customerId).filter(java.util.Objects::nonNull).toList()));
        return new Result(report, named);
    }

    /** A month as YYYY-MM; anything else is the period's refusal, as a period too long is. */
    private static YearMonth month(String value, String field) {
        try {
            return YearMonth.parse(value == null ? "" : value.strip());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A month is written YYYY-MM: " + value,
                    List.of(com.stockflow.common.api.FieldError.localized(field, "A month is written YYYY-MM",
                            "FreightPnlPeriod", "refusal.report.freightPnl.period", FreightPnlReport.MAX_MONTHS)))
                    .localized("refusal.report.freightPnl.period", FreightPnlReport.MAX_MONTHS);
        }
    }
}
