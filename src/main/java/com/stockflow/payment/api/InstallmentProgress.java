package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Portal progress excludes cancelled rows and shows the earliest reached installment still outstanding. */
public record InstallmentProgress(int installmentsPaid, int installmentsTotal, LocalDate nextDueDate,
                                  BigDecimal nextDueAmount) {
    public static final InstallmentProgress EMPTY = new InstallmentProgress(0, 0, null, null);
}
