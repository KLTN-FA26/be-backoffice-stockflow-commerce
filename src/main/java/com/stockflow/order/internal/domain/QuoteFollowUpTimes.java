package com.stockflow.order.internal.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * When a sent quote the customer has not answered is followed up (quote follow-up, plan ban-hang 2026-12-21): the
 * customer is reminded {@code expiryLead} before its validity ends (A1), and its salesperson is told once it has gone
 * unanswered for {@code unansweredAfter} - and again, the Sales Managers with them, at twice that (A3). One place for
 * the rule, so the reminder job, the hourly follow-up and the Sales work home read the same moments.
 *
 * <p>A sending is reminded of its expiry only once it is at least {@link #REMINDER_MIN_AGE} old: a quote sent with a
 * validity shorter than the lead would otherwise be "about to expire" in the same minute the customer was told it
 * arrived, two messages for one fact. It is still reminded before it lapses if it lasts longer than that day.</p>
 *
 * @param expiryLead      how long before the end of its validity the customer is reminded
 * @param unansweredAfter how long a sent quote waits for an answer before its salesperson is told
 */
public record QuoteFollowUpTimes(Duration expiryLead, Duration unansweredAfter) {

    /** How old a sending must be before its expiry reminder goes out. */
    public static final Duration REMINDER_MIN_AGE = Duration.ofDays(1);

    /** How far a sent quote has gone unanswered. */
    public enum Unanswered {
        /** Not yet {@code unansweredAfter}, or no longer waiting (expired). */
        NONE,
        /** At least {@code unansweredAfter}: its salesperson is told. */
        FIRST,
        /** At least twice {@code unansweredAfter}: its salesperson and the Sales Managers are told. */
        SECOND
    }

    public QuoteFollowUpTimes {
        Objects.requireNonNull(expiryLead, "expiryLead");
        Objects.requireNonNull(unansweredAfter, "unansweredAfter");
        if (expiryLead.isNegative() || expiryLead.isZero() || unansweredAfter.isNegative()
                || unansweredAfter.isZero()) {
            throw new IllegalArgumentException("stockflow.order.quote-follow-up.* must be positive durations");
        }
    }

    /** Whether the sending ({@code sentAt}, valid until {@code validUntil}) is due its expiry reminder at {@code now}. */
    public boolean expiryReminderDue(Instant sentAt, Instant validUntil, Instant now) {
        return now.isBefore(validUntil) && !validUntil.isAfter(expiryWindowEnd(now))
                && !sentAt.isAfter(reminderSentBy(now));
    }

    /** The latest validity a quote may have to be due its reminder at {@code now} (inclusive). */
    public Instant expiryWindowEnd(Instant now) {
        return now.plus(expiryLead);
    }

    /** The latest sending that may be reminded at {@code now} (inclusive). */
    public Instant reminderSentBy(Instant now) {
        return now.minus(REMINDER_MIN_AGE);
    }

    /** The latest sending told to its salesperson at {@code now} (inclusive). */
    public Instant firstFollowUpSentBy(Instant now) {
        return now.minus(unansweredAfter);
    }

    /** The latest sending told to its salesperson and the Sales Managers at {@code now} (inclusive). */
    public Instant secondFollowUpSentBy(Instant now) {
        return now.minus(unansweredAfter.multipliedBy(2));
    }

    /** How far the sending has gone unanswered at {@code now}; NONE once it is no longer valid. */
    public Unanswered unanswered(Instant sentAt, Instant validUntil, Instant now) {
        if (!now.isBefore(validUntil)) {
            return Unanswered.NONE;
        }
        if (!sentAt.isAfter(secondFollowUpSentBy(now))) {
            return Unanswered.SECOND;
        }
        return sentAt.isAfter(firstFollowUpSentBy(now)) ? Unanswered.NONE : Unanswered.FIRST;
    }
}
