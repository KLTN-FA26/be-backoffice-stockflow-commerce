package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The quote follow-up's moments (plan ban-hang 2026-12-21, A1 and A3), on the default three days each. */
class QuoteFollowUpTimesTest {

    private static final Instant NOW = Instant.parse("2026-12-21T03:00:00Z");
    private final QuoteFollowUpTimes times = new QuoteFollowUpTimes(Duration.ofDays(3), Duration.ofDays(3));

    @Test
    @DisplayName("A1: reminded from three days before the validity ends until it ends, never after")
    void expiryWindow() {
        Instant sent = NOW.minus(Duration.ofDays(10));
        assertThat(times.expiryReminderDue(sent, NOW.plus(Duration.ofDays(3)), NOW)).as("exactly three days left")
                .isTrue();
        assertThat(times.expiryReminderDue(sent, NOW.plus(Duration.ofDays(3)).plusSeconds(1), NOW))
                .as("a second more than three days").isFalse();
        assertThat(times.expiryReminderDue(sent, NOW.plusSeconds(1), NOW)).as("a second left").isTrue();
        assertThat(times.expiryReminderDue(sent, NOW, NOW)).as("expired at this moment").isFalse();
        assertThat(times.expiryReminderDue(sent, NOW.minusSeconds(1), NOW)).as("already expired").isFalse();
    }

    @Test
    @DisplayName("A1: a sending is at least a day old before it is reminded, so a short validity is not reminded with "
            + "its arrival")
    void minimumAge() {
        Instant validUntil = NOW.plus(Duration.ofDays(1));
        assertThat(times.expiryReminderDue(NOW.minus(Duration.ofHours(23)), validUntil, NOW)).isFalse();
        assertThat(times.expiryReminderDue(NOW.minus(Duration.ofDays(1)), validUntil, NOW)).isTrue();
        assertThat(times.reminderSentBy(NOW)).isEqualTo(NOW.minus(QuoteFollowUpTimes.REMINDER_MIN_AGE));
        assertThat(times.expiryWindowEnd(NOW)).isEqualTo(NOW.plus(Duration.ofDays(3)));
    }

    @Test
    @DisplayName("A3: unanswered from three days after sending, again from six, and no longer once it expired")
    void unansweredStages() {
        Instant validUntil = NOW.plus(Duration.ofDays(20));
        assertThat(times.unanswered(NOW.minus(Duration.ofDays(3)).plusSeconds(1), validUntil, NOW))
                .isEqualTo(QuoteFollowUpTimes.Unanswered.NONE);
        assertThat(times.unanswered(NOW.minus(Duration.ofDays(3)), validUntil, NOW))
                .isEqualTo(QuoteFollowUpTimes.Unanswered.FIRST);
        assertThat(times.unanswered(NOW.minus(Duration.ofDays(6)).plusSeconds(1), validUntil, NOW))
                .isEqualTo(QuoteFollowUpTimes.Unanswered.FIRST);
        assertThat(times.unanswered(NOW.minus(Duration.ofDays(6)), validUntil, NOW))
                .isEqualTo(QuoteFollowUpTimes.Unanswered.SECOND);
        assertThat(times.unanswered(NOW.minus(Duration.ofDays(9)), NOW, NOW)).as("expired: it waits for nothing")
                .isEqualTo(QuoteFollowUpTimes.Unanswered.NONE);
        assertThat(times.firstFollowUpSentBy(NOW)).isEqualTo(NOW.minus(Duration.ofDays(3)));
        assertThat(times.secondFollowUpSentBy(NOW)).isEqualTo(NOW.minus(Duration.ofDays(6)));
    }

    @Test
    @DisplayName("a zero or negative duration stops the start, rather than reminding everybody of everything")
    void positiveDurations() {
        assertThatThrownBy(() -> new QuoteFollowUpTimes(Duration.ZERO, Duration.ofDays(3)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteFollowUpTimes(Duration.ofDays(3), Duration.ofDays(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
