package com.stockflow.order.internal.repository;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** The period of the margin report is of Vietnam days: what {@code >= from AND < to} keeps. */
class QuoteMarginsAdapterTest {

    private static boolean inPeriod(Instant at, Instant[] bounds) {
        return !at.isBefore(bounds[0]) && at.isBefore(bounds[1]);
    }

    @Test
    @DisplayName("January in Vietnam time: a quote sent at 00:30 on the 1st is of January, 23:59 on 31 December is not")
    void vietnamDays() {
        Instant[] january = QuoteMarginsAdapter.bounds(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31));

        assertThat(january[0]).isEqualTo(Instant.parse("2026-12-31T17:00:00Z"));
        assertThat(january[1]).isEqualTo(Instant.parse("2027-01-31T17:00:00Z"));
        assertThat(inPeriod(Instant.parse("2026-12-31T17:30:00Z"), january)).as("00:30 VN on 1 January").isTrue();
        assertThat(inPeriod(Instant.parse("2026-12-31T16:59:59Z"), january)).as("23:59:59 VN on 31 December")
                .isFalse();
        assertThat(inPeriod(Instant.parse("2027-01-31T16:59:59Z"), january)).as("23:59:59 VN on 31 January")
                .isTrue();
        assertThat(inPeriod(Instant.parse("2027-01-31T17:00:00Z"), january)).as("00:00 VN on 1 February")
                .isFalse();
    }
}
