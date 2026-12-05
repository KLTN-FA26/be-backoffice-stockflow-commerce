package com.stockflow.contracts;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Reminder intent carries the outstanding amount without changing any financial fact. */
public record InstallmentReminderDue(UUID installmentId, UUID orderId, UUID customerId, String contractNumber,
                                    int seq, LocalDate reminderDate, String kind, BigDecimal outstanding,
                                    String currency, String sourceId, Integer deliveryBatchSeq,
                                    Boolean customerSuppressed) {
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
