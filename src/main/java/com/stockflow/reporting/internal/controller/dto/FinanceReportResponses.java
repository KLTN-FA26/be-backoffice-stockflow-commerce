package com.stockflow.reporting.internal.controller.dto;

import com.stockflow.common.api.PageResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The wire types of the accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính"). Amounts in
 * VND; "as of today" figures are of the Asia/Ho_Chi_Minh business day {@code asOf}.
 */
public final class FinanceReportResponses {

    private FinanceReportResponses() {
    }

    @Schema(name = "FinanceFigure", description = "What a set of rows still owes, how many rows, of how many customers")
    public record Figure(BigDecimal amount, long items, long customers) {
    }

    @Schema(name = "FinanceDueSoon", description = "Due from today to `days` days ahead, plus the installments before "
            + "delivery whose milestone came and that still owe (they block the handover)")
    public record DueSoon(BigDecimal amount, long items, long customers, int days) {
    }

    @Schema(name = "FinanceAging", description = "Receivable (installments after delivery that came, fee items) aged by "
            + "due date as of today: the receivables report's buckets (kltn-docs 15 §4.7)")
    public record Aging(BigDecimal notYetDue, BigDecimal overdue1To30, BigDecimal overdue31To60,
                        BigDecimal overdue61To90, BigDecimal overdueOver90) {
    }

    @Schema(name = "FinanceMoneyCount")
    public record MoneyCount(BigDecimal amount, long count) {
    }

    @Schema(name = "FinanceDay", description = "The RECORDED receipts received on that day")
    public record Day(LocalDate date, BigDecimal amount, long count) {
    }

    @Schema(name = "FinanceRevenue", description = "E-invoices ISSUED in the period by issue date: amounts before tax, "
            + "adjustments signed, replaced invoices left out")
    public record Revenue(BigDecimal amountExcludingTax, long count) {
    }

    @Schema(name = "FinanceEInvoices")
    public record EInvoices(
            @Schema(description = "ISSUED in the period") long issued,
            @Schema(description = "Still SUBMITTING, sent before stuckSince (now - stuck-after)") long stuck,
            Instant stuckSince,
            @Schema(description = "REJECTED, now") long rejected,
            @Schema(description = "Issued in the period with the warning ISSUED_LATE") long issuedLate,
            @Schema(description = "Carrying the warning SIGNATURE_INVALID, now") long signatureInvalid) {
    }

    @Schema(name = "FinanceVehicleCost", description = "Loads handed over in the period: their agreed prices before VAT")
    public record VehicleCost(BigDecimal amount, long trips) {
    }

    @Schema(name = "FinanceOverview")
    public record Overview(
            LocalDate asOf, LocalDate from, LocalDate to, String currency,
            @Schema(description = "Every open installment and fee item past its due day, the ones due on signing "
                    + "included") Figure overdue,
            DueSoon dueSoon,
            @Schema(description = "Every open installment and fee item: what is still to be collected") Figure open,
            @Schema(description = "Receivable overdue, never an installment due on signing (15 §4.7 Tổng quá hạn)")
            Figure overdueReceivable,
            Aging aging,
            @Schema(description = "Bank feed transactions RECEIVED or NEEDS_REVIEW, now") MoneyCount unmatched,
            @Schema(description = "RECORDED receipts received in the period") MoneyCount received,
            @Schema(description = "Every day of the period, zeros included") List<Day> receivedByDay,
            Revenue revenue, EInvoices einvoices, VehicleCost vehicleCost,
            @Schema(description = "Expected to collect: dueSoon's condition over `days` (30) days; its rows are "
                    + "/installments?set=DUE_30") DueSoon dueNext30,
            @Schema(description = "Overdue or due soon, one row once: \"x đến hạn (y quá hạn)\" is "
                    + "dueOrOverdue.items (overdue.items); its rows are /installments?set=DUE_OR_OVERDUE")
            Figure dueOrOverdue,
            Dso dso) {
    }

    @Schema(name = "FinanceDso", description = "Days sales outstanding: open.amount x periodDays / raised.amount")
    public record Dso(
            @Schema(nullable = true, description = "One decimal; null when nothing became owed in the period or the "
                    + "period does not end today (open is today's, there is no balance on a past day, 15 BR-20)")
            BigDecimal days,
            @Schema(description = "Installments and fee items created in the period, full amount") MoneyCount raised,
            long periodDays) {
    }

    @Schema(name = "FinanceInstallmentRow")
    public record InstallmentRow(UUID id, UUID customerId, @Schema(nullable = true) String customerName,
                                 UUID contractId, String contractNumber, UUID orderId, String orderNumber, String name,
                                 String milestone, String status, BigDecimal amount, BigDecimal outstanding,
                                 @Schema(nullable = true) LocalDate dueDate, int daysOverdue, boolean blocksHandover,
                                 Instant lastModifiedAt) {
    }

    @Schema(name = "FinanceInstallments", description = "The rows of one figure and the totals of all of them")
    public record Installments(PageResponse<InstallmentRow> rows, Figure totals) {
    }

    @Schema(name = "FinanceTripOrder")
    public record TripOrder(UUID orderId, String orderNumber, UUID customerId,
                            @Schema(nullable = true) String customerName) {
    }

    @Schema(name = "FinanceTrip")
    public record Trip(UUID loadId, String code, Instant dispatchedAt, @Schema(nullable = true) String vehiclePlate,
                       @Schema(nullable = true) String driverName, @Schema(nullable = true) String driverPhone,
                       @Schema(nullable = true, description = "Agreed price before VAT") BigDecimal price,
                       @Schema(allowableValues = {"DELIVERED", "DELIVERY_FAILED", "IN_TRANSIT"}) String result,
                       List<TripOrder> orders) {
    }

    @Schema(name = "FinanceTrips")
    public record Trips(PageResponse<Trip> rows, VehicleCost totals) {
    }

    @Schema(name = "FinanceContractRow")
    public record ContractRow(UUID contractId, String contractNumber, UUID orderId, String orderNumber,
                              UUID customerId, @Schema(nullable = true) String customerName, LocalDate signedOn,
                              String status, String currency, BigDecimal value, BigDecimal paid, BigDecimal owed,
                              BigDecimal overdue, BigDecimal notYetDue, BigDecimal reduced) {
    }

    @Schema(name = "FinanceContractTotals")
    public record ContractTotals(long contracts, BigDecimal value, BigDecimal paid, BigDecimal owed,
                                 BigDecimal overdue, BigDecimal notYetDue, BigDecimal reduced) {
    }

    @Schema(name = "FinanceContracts")
    public record Contracts(PageResponse<ContractRow> rows, ContractTotals totals) {
    }
}
