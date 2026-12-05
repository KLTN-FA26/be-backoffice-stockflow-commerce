package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Read-only accounting evidence. All dates use the installment business calendar. */
public interface AccountingReadModel {
    LocalDate today();
    List<Receipt> receipts(LocalDate from, LocalDate to, UUID customerId, String status);
    List<Forecast> forecast(LocalDate today);
    List<DebtEvent> debtEvents(UUID customerId);

    record PaidLine(UUID installmentId, int seq, String name, String contractNumber, String orderNumber,
                    BigDecimal amount) { }

    /** Source is SEPAY when provenance is retained, otherwise UNSPECIFIED: there is no stored manual payment method. */
    record Receipt(UUID id, LocalDate receivedOn, String reference, UUID customerId, BigDecimal amount,
                   String currency, String source, String sepayId, String bankReference, List<PaidLine> lines,
                   UUID recordedBy, String status, Instant voidedAt) { }

    /** Windows include today through today+6 / today+29; overdue is a subset of due. */
    record Forecast(String currency, BigDecimal next7Days, BigDecimal next30Days,
                    BigDecimal beforeDeliveryWaiting, long dueIncludingOverdueCount, long overdueCount) { }

    enum DebtKind { CHARGE, RECEIPT, RECEIPT_VOIDED, REDUCTION, CANCELLED, SETTLEMENT, REFUND }

    /**
     * Stored evidence, ordered by business date, kind and stable key. Before-delivery installments are outside K3
     * totalOwed, so their events are informational. Refunds/settlements do not directly change installment debt;
     * their reductions and fee installments do. A null date means the original event date was not retained.
     */
    record DebtEvent(LocalDate date, String key, UUID installmentId, String currency, DebtKind kind,
                     String reference, String contractNumber, String orderNumber, Integer seq, String name,
                     BigDecimal amount, boolean affectsOwed, String note) { }
}
