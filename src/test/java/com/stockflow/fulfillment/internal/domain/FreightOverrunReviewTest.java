package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** A freight overrun review's states and the four-eyes rule (VC-12; HOP-DONG-API §1.10, F5-F8). */
class FreightOverrunReviewTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID LOAD = UUID.randomUUID();
    private static final UUID CARRIER = UUID.randomUUID();
    private static final UUID DISPATCHER = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();
    private static final BigDecimal TEN = new BigDecimal("10.00");
    /** §1.13: batch 1's vehicle, every carton budgeted. */
    private static final LoadFreightBudget BUDGET = new LoadFreightBudget(new BigDecimal("1760000"),
            LoadFreightBudget.Status.FULL, 210, 0, List.of());

    private static FreightOverrunReview asked(String price) {
        return FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), LOAD, "LD-1", CARRIER,
                new BigDecimal(price), FreightOverrunRule.PriceSource.DISPATCHER, null, null, BUDGET, TEN,
                "  Mưa bão, chỉ còn xe này  ", DISPATCHER, NOW);
    }

    private static ErrorCode code(Runnable call) {
        return catchThrowableOfType(BusinessException.class, call::run).errorCode();
    }

    @Test
    @DisplayName("asked at or above the threshold: REQUESTED with the budget, threshold and overrun of the moment")
    void requested() {
        FreightOverrunReview review = asked("2300000");

        var s = review.snapshot();
        assertThat(s.status()).isEqualTo(FreightOverrunReview.Status.REQUESTED);
        assertThat(s.freightBudget()).isEqualByComparingTo("1760000");
        assertThat(s.thresholdPercent()).isEqualByComparingTo("10");
        assertThat(s.overrunPercent()).isEqualByComparingTo("30.68");
        assertThat(s.requestNote()).isEqualTo("Mưa bão, chỉ còn xe này");
        assertThat(review.approvalLimit()).isEqualByComparingTo("1936000");
        assertThat(review.approval()).isEmpty();
    }

    @Test
    @DisplayName("not asked when not needed: under the threshold, or a trip with no budget (FREIGHT_OVERRUN_NOT_NEEDED)")
    void notNeeded() {
        assertThat(code(() -> asked("1935999"))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_NOT_NEEDED);
        LoadFreightBudget none = new LoadFreightBudget(null, LoadFreightBudget.Status.NONE, 4, 4, List.of());
        assertThat(code(() -> FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), LOAD, "LD-1",
                CARRIER, new BigDecimal("9000000"), FreightOverrunRule.PriceSource.DISPATCHER, null, null, none, TEN,
                "x", DISPATCHER, NOW))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_NOT_NEEDED);
    }

    @Test
    @DisplayName("a request says why (1..500) and asks a price above 0")
    void noteAndPrice() {
        assertThat(code(() -> FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), LOAD, "LD-1",
                CARRIER, new BigDecimal("2300000"), FreightOverrunRule.PriceSource.DISPATCHER, null, null, BUDGET,
                TEN, "   ", DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(() -> FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), LOAD, "LD-1",
                CARRIER, new BigDecimal("2300000"), FreightOverrunRule.PriceSource.DISPATCHER, null, null, BUDGET,
                TEN, "x".repeat(501), DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(code(() -> FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), LOAD, "LD-1",
                CARRIER, BigDecimal.ZERO, FreightOverrunRule.PriceSource.DISPATCHER, null, null, BUDGET, TEN, "x",
                DISPATCHER, NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("four eyes: whoever asked neither approves nor rejects it (403 FREIGHT_OVERRUN_REVIEW_SELF)")
    void fourEyes() {
        FreightOverrunReview review = asked("2300000");

        assertThat(code(() -> review.approve(DISPATCHER, null, NOW))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_SELF);
        assertThat(code(() -> review.reject(DISPATCHER, "no", NOW))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_SELF);
        assertThat(review.status()).isEqualTo(FreightOverrunReview.Status.REQUESTED);
        assertThat(ErrorCode.FREIGHT_OVERRUN_REVIEW_SELF.httpStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("approved: usable while the trip's budget is unchanged, and an approval for this carrier up to its price")
    void approved() {
        FreightOverrunReview review = asked("2300000");
        review.approve(MANAGER, "  ", NOW);

        assertThat(review.status()).isEqualTo(FreightOverrunReview.Status.APPROVED);
        assertThat(review.decidedBy()).isEqualTo(MANAGER);
        assertThat(review.decisionNote()).as("a blank note is none").isNull();
        assertThat(review.usable(new BigDecimal("1760000.0000"))).isTrue();
        assertThat(review.usable(new BigDecimal("1700000"))).as("the goods changed").isFalse();
        assertThat(review.approval()).hasValueSatisfying(a -> {
            assertThat(a.carrierId()).isEqualTo(CARRIER);
            assertThat(a.price()).isEqualByComparingTo("2300000");
        });
        assertThat(code(() -> review.reject(UUID.randomUUID(), "late", NOW)))
                .isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_PENDING);
        assertThat(code(() -> review.withdraw(DISPATCHER, NOW))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_PENDING);
    }

    @Test
    @DisplayName("rejected with the reason the dispatcher is told; a rejection without one is refused")
    void rejected() {
        FreightOverrunReview review = asked("2300000");
        assertThat(code(() -> review.reject(MANAGER, " ", NOW))).isEqualTo(ErrorCode.VALIDATION_FAILED);

        review.reject(MANAGER, "Đặt hãng khác, giá này quá cao", NOW);

        assertThat(review.status()).isEqualTo(FreightOverrunReview.Status.REJECTED);
        assertThat(review.decisionNote()).isEqualTo("Đặt hãng khác, giá này quá cao");
        assertThat(review.usable(new BigDecimal("1760000"))).isFalse();
        assertThat(review.approval()).isEmpty();
    }

    @Test
    @DisplayName("withdrawn while it waits, by a dispatcher - the one who asked included")
    void withdrawn() {
        FreightOverrunReview review = asked("2300000");
        review.withdraw(DISPATCHER, NOW);

        assertThat(review.status()).isEqualTo(FreightOverrunReview.Status.WITHDRAWN);
        assertThat(review.snapshot().decidedAt()).isEqualTo(NOW);
        assertThat(code(() -> review.approve(MANAGER, null, NOW))).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_PENDING);
    }
}
