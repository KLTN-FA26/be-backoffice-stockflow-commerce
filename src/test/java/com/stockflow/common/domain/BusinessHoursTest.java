package com.stockflow.common.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The shared working calendar (P6 of the quote rework): Monday to Saturday, 08:00-17:30, Vietnam time, no public
 * holidays. 2026-11-13 is a Friday, 11-14 a Saturday, 11-15 a Sunday, 11-16 a Monday.
 */
class BusinessHoursTest {

    private static final BusinessHours HOURS = BusinessHours.standard();

    private static Instant at(int month, int day, int hour, int minute) {
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, BusinessCalendar.ZONE).toInstant();
    }

    @Test
    @DisplayName("standard() is the decided calendar: Monday to Saturday, 08:00 to 17:30, Asia/Ho_Chi_Minh")
    void standardCalendar() {
        assertThat(HOURS.zone()).isEqualTo(BusinessCalendar.ZONE);
        assertThat(HOURS.days()).isEqualTo(EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.SATURDAY));
        assertThat(HOURS.opens()).isEqualTo(LocalTime.of(8, 0));
        assertThat(HOURS.closes()).isEqualTo(LocalTime.of(17, 30));
    }

    @Test
    @DisplayName("Sunday is not a working day, Saturday is; a public holiday is one, since none was decided")
    void workingDays() {
        assertThat(HOURS.isWorkingDay(LocalDate.of(2026, 11, 15))).as("Sunday").isFalse();
        assertThat(HOURS.isWorkingDay(LocalDate.of(2026, 11, 14))).as("Saturday").isTrue();
        assertThat(HOURS.isWorkingDay(LocalDate.of(2026, 11, 16))).as("Monday").isTrue();
        assertThat(HOURS.isWorkingDay(LocalDate.of(2026, 9, 2))).as("National Day, a Wednesday").isTrue();
        assertThat(HOURS.isWorkingDay(at(11, 15, 23, 0))).as("Sunday night").isFalse();
        assertThat(HOURS.isWorkingDay(at(11, 14, 23, 0))).as("Saturday night, closed but a working day").isTrue();
        assertThat(HOURS.isWorkingDay(Instant.parse("2026-11-15T17:30:00Z")))
                .as("Sunday 17:30 UTC is Monday 00:30 in Vietnam").isTrue();
    }

    @Test
    @DisplayName("Working hours run in the opening hours only and skip Sunday")
    void plusWorkingHours() {
        assertThat(HOURS.plusWorkingHours(at(11, 13, 9, 0), 1)).isEqualTo(at(11, 13, 10, 0));
        assertThat(HOURS.plusWorkingHours(at(11, 13, 16, 30), 2)).as("one hour today, one tomorrow")
                .isEqualTo(at(11, 14, 9, 0));
        assertThat(HOURS.plusWorkingHours(at(11, 14, 17, 0), 1)).as("Saturday late: over Sunday")
                .isEqualTo(at(11, 16, 8, 30));
        assertThat(HOURS.plusWorkingHours(at(11, 15, 12, 0), 3)).as("Sunday: from Monday's opening")
                .isEqualTo(at(11, 16, 11, 0));
        assertThat(HOURS.plusWorkingHours(at(11, 13, 20, 0), 8)).as("after closing: from the next opening")
                .isEqualTo(at(11, 14, 16, 0));
        assertThat(HOURS.plusWorkingHours(at(11, 13, 8, 0), 19)).as("two whole days of 9.5 hours")
                .isEqualTo(at(11, 14, 17, 30));
        assertThatThrownBy(() -> HOURS.plusWorkingHours(at(11, 13, 9, 0), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Working days keep the time of day and skip Sunday; from outside the hours they end at closing")
    void plusWorkingDays() {
        assertThat(HOURS.plusWorkingDays(at(11, 13, 10, 0), 1)).as("Friday -> Saturday").isEqualTo(at(11, 14, 10, 0));
        assertThat(HOURS.plusWorkingDays(at(11, 14, 10, 0), 1)).as("Saturday -> Monday").isEqualTo(at(11, 16, 10, 0));
        assertThat(HOURS.plusWorkingDays(at(11, 15, 10, 0), 1)).as("Sunday -> Monday's closing")
                .isEqualTo(at(11, 16, 17, 30));
        assertThat(HOURS.plusWorkingDays(at(11, 13, 19, 0), 1)).as("Friday evening -> Saturday's closing")
                .isEqualTo(at(11, 14, 17, 30));
        assertThatThrownBy(() -> HOURS.plusWorkingDays(at(11, 13, 9, 0), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("The next working moment at a time of day: today if not past, never on Sunday")
    void nextWorkingMomentAt() {
        LocalTime eight = LocalTime.of(8, 0);
        assertThat(HOURS.nextWorkingMomentAt(at(11, 13, 7, 0), eight)).as("before it, today")
                .isEqualTo(at(11, 13, 8, 0));
        assertThat(HOURS.nextWorkingMomentAt(at(11, 13, 8, 0), eight)).as("exactly at it: itself")
                .isEqualTo(at(11, 13, 8, 0));
        assertThat(HOURS.nextWorkingMomentAt(at(11, 13, 8, 1), eight)).as("just past: tomorrow")
                .isEqualTo(at(11, 14, 8, 0));
        assertThat(HOURS.nextWorkingMomentAt(at(11, 14, 9, 0), eight)).as("Saturday past it: Monday")
                .isEqualTo(at(11, 16, 8, 0));
        assertThat(HOURS.nextWorkingMomentAt(at(11, 15, 7, 0), eight)).as("Sunday: Monday")
                .isEqualTo(at(11, 16, 8, 0));
        assertThat(HOURS.nextWorkingMomentAt(at(11, 13, 20, 0), LocalTime.of(19, 0)))
                .as("a time outside the opening hours is allowed").isEqualTo(at(11, 14, 19, 0));

        BusinessHours mondaysOnly = new BusinessHours(BusinessCalendar.ZONE, Set.of(DayOfWeek.MONDAY),
                LocalTime.of(8, 0), LocalTime.of(17, 0));
        assertThat(mondaysOnly.nextWorkingMomentAt(at(11, 16, 9, 0), eight)).as("a week on")
                .isEqualTo(at(11, 23, 8, 0));
    }

    @Test
    @DisplayName("The chat's operations keep their meaning in the shared class")
    void chatOperations() {
        Instant saturdayLate = at(11, 14, 17, 25);
        assertThat(HOURS.plus(saturdayLate, Duration.ofMinutes(15))).isEqualTo(at(11, 16, 8, 10));
        assertThat(HOURS.between(saturdayLate, at(11, 16, 8, 10))).isEqualTo(Duration.ofMinutes(15));
        assertThat(HOURS.isOpenAt(at(11, 14, 17, 29))).isTrue();
        assertThat(HOURS.isOpenAt(at(11, 14, 17, 30))).as("closing is closed").isFalse();
        assertThat(HOURS.nextOpening(at(11, 14, 18, 0))).isEqualTo(at(11, 16, 8, 0));
        assertThat(HOURS.nextOpening(at(11, 16, 9, 0))).isEqualTo(at(11, 16, 9, 0));
    }

    @Test
    @DisplayName("A calendar needs a working day and opens before it closes")
    void refusesNonsense() {
        assertThatThrownBy(() -> new BusinessHours(BusinessCalendar.ZONE, Set.of(), LocalTime.of(8, 0),
                LocalTime.of(17, 0))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BusinessHours(BusinessCalendar.ZONE, Set.of(DayOfWeek.MONDAY),
                LocalTime.of(17, 0), LocalTime.of(8, 0))).isInstanceOf(IllegalArgumentException.class);
    }
}
