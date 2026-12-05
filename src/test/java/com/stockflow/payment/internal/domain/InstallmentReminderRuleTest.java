package com.stockflow.payment.internal.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static com.stockflow.payment.internal.domain.InstallmentReminderRule.Kind;
import static org.assertj.core.api.Assertions.assertThat;

class InstallmentReminderRuleTest {
    private static final LocalDate DUE = LocalDate.of(2026, 12, 10);

    @Test
    void selectsTheScheduledDays() {
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE.minusDays(3)))
                .contains(Kind.THREE_DAYS_BEFORE);
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE)).contains(Kind.ON_DATE);
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.PARTIALLY_PAID, DUE.plusDays(1)))
                .contains(Kind.ONE_DAY_OVERDUE);
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE.plusDays(7)))
                .contains(Kind.SEVEN_DAYS_OVERDUE);
        for (int days : new int[]{-4, -2, -1, 4, 6, 10, 365}) {
            assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE.plusDays(days))).isEmpty();
        }
    }

    @Test
    void anOverdueReminderAMissedMorningCatchesUpWithinThreeDays() {
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE.plusDays(3)))
                .contains(Kind.ONE_DAY_OVERDUE);
        assertThat(InstallmentReminderRule.due(DUE, null, InstallmentStatus.DUE, DUE.plusDays(9)))
                .contains(Kind.SEVEN_DAYS_OVERDUE);
    }

    @Test
    void aMovedDateSchedulesAgainstTheNewDate() {
        LocalDate moved = DUE.plusDays(10);
        assertThat(InstallmentReminderRule.due(moved, null, InstallmentStatus.DUE, DUE)).isEmpty();
        assertThat(InstallmentReminderRule.due(moved, null, InstallmentStatus.DUE, moved)).contains(Kind.ON_DATE);
    }

    @Test
    void beforeDeliveryUsesReleasePlusThreeOnlyForReminders() {
        Installment i = Installment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "HD-TEST", "SO-TEST", 1, "Before delivery", InstallmentMilestone.BEFORE_DELIVERY, null, null,
                BigDecimal.TEN, "VND", null);
        i.reach(Instant.parse("2026-12-07T03:00:00Z"), DUE.minusDays(3));
        assertThat(InstallmentReminderRule.due(i.dueDate(), DUE, i.status(), DUE.plusDays(7)))
                .contains(Kind.SEVEN_DAYS_OVERDUE);
        assertThat(i.dueDate()).isNull();
        assertThat(i.overdue(DUE.plusYears(1))).isFalse();
    }

    @Test
    void noMilestonePaidOrCancelledMeansNoReminder() {
        for (InstallmentStatus status : new InstallmentStatus[]{InstallmentStatus.PAID, InstallmentStatus.CANCELLED,
                InstallmentStatus.NOT_DUE}) {
            assertThat(InstallmentReminderRule.due(DUE, null, status, DUE)).isEmpty();
        }
        assertThat(InstallmentReminderRule.due(null, null, InstallmentStatus.DUE, DUE)).isEmpty();
    }
}
