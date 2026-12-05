package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Reminder intent carries the outstanding amount without changing any financial fact. {@code handoverGranted}: a
 * PACKING reminder of an installment a live deliver-before-payment grant lifts (its own batch's money before delivery),
 * worded "may be delivered before payment" instead of "pay to ship"; null or false otherwise.
 */
public record InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                    int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                    String currency, String sourceId, Integer deliveryBatchSeq,
                                    Boolean customerSuppressed, Boolean handoverGranted) {
    /** No grant known: every reminder but a packing one of a granted batch. */
    public InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                  int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                  String currency, String sourceId, Integer deliveryBatchSeq,
                                  Boolean customerSuppressed) {
        this(installmentId, orderId, customerId, contractNumber, seq, reminderDate, kind, outstanding, currency,
                sourceId, deliveryBatchSeq, customerSuppressed, null);
    }

    public InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                  int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                  String currency) {
        this(installmentId, orderId, customerId, contractNumber, seq, reminderDate, kind, outstanding, currency,
                installmentId + ":" + reminderDate, null, false);
    }

    public InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                  int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                  String currency, Boolean customerSuppressed) {
        this(installmentId, orderId, customerId, contractNumber, seq, reminderDate, kind, outstanding, currency,
                installmentId + ":" + reminderDate, null, customerSuppressed);
    }

    public InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                  int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                  String currency, String sourceId, Integer deliveryBatchSeq) {
        this(installmentId, orderId, customerId, contractNumber, seq, reminderDate, kind, outstanding, currency,
                sourceId, deliveryBatchSeq, false);
    }
}
