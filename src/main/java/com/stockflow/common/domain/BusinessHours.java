package com.stockflow.common.domain;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * The company's working calendar: the days and hours staff work, read in one zone. Decided for the Sales chat
 * (kltn-docs 16 §4.1 step 3, open question F3; 2026-11-13: 08:00-17:30, Monday to Saturday, Vietnam time) and shared
 * here so every clock counted in working time - the chat's answer targets, a cost request's or a price review's due
 * time, a digest sent on working days only - counts in one calendar rather than in copies that drift apart.
 *
 * <p>A target in working time skips what is not: a first answer due in 15 minutes is due 15 working minutes later, so a
 * question asked at 17:25 on Saturday is due at 08:10 on Monday - not overdue all Sunday.</p>
 *
 * <p>No public holidays: none was decided, and a holiday counted as a working day only makes an alert early, never a
 * request forgotten.</p>
 *
 * <p>Pure: every method takes the moment it counts from, so callers pass their own {@code Clock}'s reading and tests
 * need none. Who configures the hours stays with the caller - the chat reads them from {@code stockflow.chat.business-*};
 * {@link #standard()} is the decided calendar for a module that has no setting of its own.</p>
 */
public record BusinessHours(ZoneId zone, Set<DayOfWeek> days, LocalTime opens, LocalTime closes) {

    public BusinessHours {
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(opens, "opens");
        Objects.requireNonNull(closes, "closes");
        if (days == null || days.isEmpty()) {
            throw new IllegalArgumentException("Business hours need at least one working day");
        }
        if (!opens.isBefore(closes)) {
            throw new IllegalArgumentException("Business hours open before they close");
        }
        days = Set.copyOf(EnumSet.copyOf(days));
    }

    /**
     * The decided calendar: Monday to Saturday, 08:00 to 17:30, Vietnam time. The chat's setting defaults to the same
     * values ({@code ChatProperties}); a test keeps the two equal.
     */
    public static BusinessHours standard() {
        return new BusinessHours(BusinessCalendar.ZONE, EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.SATURDAY),
                LocalTime.of(8, 0), LocalTime.of(17, 30));
    }

    /** Whether Sales are at work at {@code at}. */
    public boolean isOpenAt(Instant at) {
        ZonedDateTime local = at.atZone(zone);
        LocalTime time = local.toLocalTime();
        return days.contains(local.getDayOfWeek()) && !time.isBefore(opens) && time.isBefore(closes);
    }

    /** Whether {@code date} (a day of this calendar's zone) is a working day. */
    public boolean isWorkingDay(LocalDate date) {
        return days.contains(date.getDayOfWeek());
    }

    /** Whether the day {@code at} falls on, in this calendar's zone, is a working day - whatever the hour. */
    public boolean isWorkingDay(Instant at) {
        return isWorkingDay(at.atZone(zone).toLocalDate());
    }

    /** {@code at} itself while open; otherwise the next opening. */
    public Instant nextOpening(Instant at) {
        ZonedDateTime local = at.atZone(zone);
        LocalDate day = local.toLocalDate();
        for (int i = 0; i <= 7; i++) {
            LocalDate candidate = day.plusDays(i);
            if (!days.contains(candidate.getDayOfWeek())) {
                continue;
            }
            Instant open = candidate.atTime(opens).atZone(zone).toInstant();
            Instant close = candidate.atTime(closes).atZone(zone).toInstant();
            if (at.isBefore(open)) {
                return open;
            }
            if (at.isBefore(close)) {
                return at;
            }
        }
        throw new IllegalStateException("No working day within a week");
    }

    /**
     * The first moment at or after {@code from} that is {@code time} o'clock on a working day: when something sent "each
     * working day at 08:00" goes next. {@code time} need not lie within the opening hours. Asked at 08:00 on a working
     * day for 08:00, the answer is {@code from} itself, so a job that runs at the time finds its own run due.
     */
    public Instant nextWorkingMomentAt(Instant from, LocalTime time) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(time, "time");
        LocalDate day = from.atZone(zone).toLocalDate();
        for (int i = 0; i <= 8; i++) {
            LocalDate candidate = day.plusDays(i);
            if (!isWorkingDay(candidate)) {
                continue;
            }
            Instant moment = candidate.atTime(time).atZone(zone).toInstant();
            if (!moment.isBefore(from)) {
                return moment;
            }
        }
        throw new IllegalStateException("No working day within a week");
    }

    /** The moment {@code amount} of working time after {@code from}: what a target in business hours is due at. */
    public Instant plus(Instant from, Duration amount) {
        Objects.requireNonNull(amount, "amount");
        Instant cursor = nextOpening(from);
        Duration left = amount;
        while (true) {
            Instant close = cursor.atZone(zone).toLocalDate().atTime(closes).atZone(zone).toInstant();
            Duration today = Duration.between(cursor, close);
            if (left.compareTo(today) <= 0) {
                return cursor.plus(left);
            }
            left = left.minus(today);
            cursor = nextOpening(close);
        }
    }

    /**
     * The moment {@code hours} working hours after {@code from} - {@link #plus} in whole hours, for a due time set in
     * hours. Asked outside business hours, the hours run from the next opening.
     */
    public Instant plusWorkingHours(Instant from, int hours) {
        if (hours < 1) {
            throw new IllegalArgumentException("At least one working hour");
        }
        return plus(from, Duration.ofHours(hours));
    }

    /**
     * The moment {@code days} working days after {@code from}: the same time of day that many working days on, a
     * non-working day skipped (16 BR-09, the resolution target). Asked on Saturday at 17:00, two working days are due
     * on Tuesday at 17:00; asked outside business hours, they run from the next opening, so the second day ends at
     * closing. Counted as {@code days} times the working day's length, so a day and its hours stay one calendar.
     */
    public Instant plusWorkingDays(Instant from, int days) {
        if (days < 1) {
            throw new IllegalArgumentException("At least one working day");
        }
        return plus(from, Duration.between(opens, closes).multipliedBy(days));
    }

    /** Working time between two moments: how long a customer really waited (16 BR-09 measured in business hours). */
    public Duration between(Instant from, Instant to) {
        if (!to.isAfter(from)) {
            return Duration.ZERO;
        }
        Duration total = Duration.ZERO;
        Instant cursor = nextOpening(from);
        while (cursor.isBefore(to)) {
            Instant close = cursor.atZone(zone).toLocalDate().atTime(closes).atZone(zone).toInstant();
            Instant end = close.isBefore(to) ? close : to;
            total = total.plus(Duration.between(cursor, end));
            cursor = nextOpening(close);
        }
        return total;
    }
}
