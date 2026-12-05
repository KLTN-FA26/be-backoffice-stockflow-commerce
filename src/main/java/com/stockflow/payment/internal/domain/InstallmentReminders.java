package com.stockflow.payment.internal.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Delivery intent lives separately from the installment's financial lifecycle. */
public interface InstallmentReminders {
    record Candidate(UUID installmentId, LocalDate remindFrom) { }
    List<Candidate> candidates(LocalDate today);
    boolean claim(UUID installmentId, InstallmentReminderRule.Kind kind, LocalDate date);
}
