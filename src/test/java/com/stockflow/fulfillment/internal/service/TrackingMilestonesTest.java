package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The rules of a milestone the warehouse manager types (kltn-docs 09 §4.5, decision 2026-12-02). */
class TrackingMilestonesTest {

    private static final Instant LEFT = Instant.parse("2026-12-02T03:00:00Z");
    private static final Instant NOW = LEFT.plus(Duration.ofHours(5));

    @Test
    @DisplayName("PICKED_UP and IN_TRANSIT only, in any case; anything else is 400 on milestone")
    void theTwoMilestones() {
        assertThat(TrackingMilestones.milestone("picked_up")).isEqualTo("PICKED_UP");
        assertThat(TrackingMilestones.milestone(" IN_TRANSIT ")).isEqualTo("IN_TRANSIT");
        for (String other : new String[] {null, "", "DELIVERED", "RETURNED", "RETURNING"}) {
            assertThatThrownBy(() -> TrackingMilestones.milestone(other)).isInstanceOfSatisfying(
                    BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                        assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("milestone");
                    });
        }
    }

    @Test
    @DisplayName("only on a load that left: any other status is TRACKING_MILESTONE_LOAD_NOT_DISPATCHED")
    void onlyOnALoadThatLeft() {
        for (LoadStatus status : LoadStatus.values()) {
            if (status == LoadStatus.DISPATCHED) {
                continue;
            }
            assertThatThrownBy(() -> TrackingMilestones.requireRecordable("LD-1", status, null, NOW, NOW))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                            .isEqualTo(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED));
        }
    }

    @Test
    @DisplayName("the time the carrier gave: required, not before the vehicle left, not later than now + 5 minutes")
    void theReportedTime() {
        assertThatCode(() -> TrackingMilestones.requireRecordable("LD-1", LoadStatus.DISPATCHED, LEFT, LEFT, NOW))
                .doesNotThrowAnyException();
        assertThatCode(() -> TrackingMilestones.requireRecordable("LD-1", LoadStatus.DISPATCHED, LEFT.plusSeconds(40),
                LEFT, NOW)).as("typed to the minute the vehicle left").doesNotThrowAnyException();
        assertThatCode(() -> TrackingMilestones.requireRecordable("LD-1", LoadStatus.DISPATCHED, LEFT,
                NOW.plus(Duration.ofMinutes(5)), NOW)).as("a clock a little ahead").doesNotThrowAnyException();
        for (Instant wrong : new Instant[] {null, LEFT.minusSeconds(1), NOW.plus(Duration.ofMinutes(6))}) {
            assertThatThrownBy(() -> TrackingMilestones.requireRecordable("LD-1", LoadStatus.DISPATCHED, LEFT, wrong,
                    NOW)).isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                        assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("reportedAt");
                    });
        }
    }
}
