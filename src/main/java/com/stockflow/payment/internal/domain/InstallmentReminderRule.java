package com.stockflow.payment.internal.domain;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Which reminder an installment is owed on a day. Before-delivery reminders have their own anchor so they can never
 * create financial overdue. The two overdue reminders keep a three-day window so a morning the job did not run (a
 * redeploy, a restart) is caught up the next morning; each is still sent once (installment_reminder). The reminders
 * before and on the due day stay exact: caught up late they would land right after the "due" notice.
 */
public final class InstallmentReminderRule {
    private InstallmentReminderRule() { }

    public enum Kind { THREE_DAYS_BEFORE, ON_DATE, ONE_DAY_OVERDUE, SEVEN_DAYS_OVERDUE }

    public static Optional<Kind> due(LocalDate dueDate, LocalDate remindFrom, InstallmentStatus status,
                                      LocalDate today) {
        if (status != InstallmentStatus.DUE && status != InstallmentStatus.PARTIALLY_PAID) {
            return Optional.empty();
        }
        LocalDate anchor = dueDate == null ? remindFrom : dueDate;
        if (anchor == null) {
            return Optional.empty();
        }
        long days = ChronoUnit.DAYS.between(anchor, today);
        if (days == -3) return Optional.of(Kind.THREE_DAYS_BEFORE);
        if (days == 0) return Optional.of(Kind.ON_DATE);
        if (days >= 1 && days <= 3) return Optional.of(Kind.ONE_DAY_OVERDUE);
        if (days >= 7 && days <= 9) return Optional.of(Kind.SEVEN_DAYS_OVERDUE);
        return Optional.empty();
    }
}
