package com.stockflow.design.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Since when a design is in its status, from the times it keeps (B4.1). */
class DesignStatusSinceTest {

    private static final Instant CREATED = Instant.parse("2026-12-01T01:00:00Z");
    private static final Instant SUBMITTED = Instant.parse("2026-12-02T01:00:00Z");
    private static final Instant FORWARDED = Instant.parse("2026-12-03T01:00:00Z");
    private static final Instant REVIEWED = Instant.parse("2026-12-04T01:00:00Z");
    private static final Instant ARCHIVED = Instant.parse("2026-12-05T01:00:00Z");

    @Test
    @DisplayName("Each status reads its own moment; PENDING_REVIEW falls back to the submission with no round")
    void eachStatus() {
        assertThat(DesignStatusSince.of(DesignStatus.SALES_REVIEW, CREATED, SUBMITTED, null, null, null))
                .isEqualTo(SUBMITTED);
        assertThat(DesignStatusSince.of(DesignStatus.PENDING_REVIEW, CREATED, SUBMITTED, null, null, FORWARDED))
                .isEqualTo(FORWARDED);
        assertThat(DesignStatusSince.of(DesignStatus.PENDING_REVIEW, CREATED, SUBMITTED, null, null, null))
                .isEqualTo(SUBMITTED);
        assertThat(DesignStatusSince.of(DesignStatus.APPROVED, CREATED, SUBMITTED, REVIEWED, null, FORWARDED))
                .isEqualTo(REVIEWED);
        assertThat(DesignStatusSince.of(DesignStatus.ARCHIVED, CREATED, SUBMITTED, REVIEWED, ARCHIVED, null))
                .isEqualTo(ARCHIVED);
        assertThat(DesignStatusSince.of(null, CREATED, null, null, null, null)).isNull();
    }

    @Test
    @DisplayName("A draft: never submitted - its creation; returned - the return; withdrawn after a return - the "
            + "submission it withdrew")
    void drafts() {
        assertThat(DesignStatusSince.of(DesignStatus.DRAFT, CREATED, null, null, null, null)).isEqualTo(CREATED);
        assertThat(DesignStatusSince.of(DesignStatus.DRAFT, CREATED, SUBMITTED, REVIEWED, null, null))
                .isEqualTo(REVIEWED);
        Instant resubmitted = REVIEWED.plusSeconds(3600);
        assertThat(DesignStatusSince.of(DesignStatus.DRAFT, CREATED, resubmitted, REVIEWED, null, null))
                .isEqualTo(resubmitted);
    }
}
