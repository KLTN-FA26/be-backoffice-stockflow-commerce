package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A design asked again on the open request of the same address (flow audit 2026-12-03 §3.2, rule 1): never overwritten
 * unseen, a second click changes nothing, ADD stays within the cartons limit.
 */
class QuoteRequestRulesTest {

    private static final int MAX = QuoteRequestRules.MAX_CARTONS;

    @Test
    void theSameCartonsAgainChangeNothingAndOtherCartonsWaitForAChoice() {
        assertThat(QuoteRequestRules.askedAgain(40, 40, null, "lines[0].")).as("a second click").isEqualTo(40);
        assertThat(QuoteRequestRules.askedAgain(40, 50, null, "lines[0].")).as("the customer must choose").isNull();
        assertThat(QuoteRequestRules.askedAgain(40, 50, WhenAsked.REPLACE, "lines[0].")).isEqualTo(50);
        assertThat(QuoteRequestRules.askedAgain(40, 40, WhenAsked.REPLACE, "lines[0].")).isEqualTo(40);
        assertThat(QuoteRequestRules.askedAgain(40, 50, WhenAsked.ADD, "lines[0].")).isEqualTo(90);
        assertThat(QuoteRequestRules.askedAgain(40, 40, WhenAsked.ADD, "lines[0].")).as("ADD said so").isEqualTo(80);
    }

    @Test
    void addingOverTheLimitIsRefusedOnTheLinesCartons() {
        assertThat(QuoteRequestRules.askedAgain(MAX - 10, 10, WhenAsked.ADD, "lines[2].")).isEqualTo(MAX);
        BusinessException refused = catchThrowableOfType(BusinessException.class,
                () -> QuoteRequestRules.askedAgain(MAX - 10, 11, WhenAsked.ADD, "lines[2]."));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused.fieldErrors()).extracting(e -> e.field()).containsExactly("lines[2].cartons");
        assertThat(QuoteRequestRules.askedAgain(MAX, MAX, WhenAsked.REPLACE, "lines[0].")).as("no sum, no overflow")
                .isEqualTo(MAX);
    }

    @Test
    void addIsOfferedOnlyWhileItStaysWithinTheLimit() {
        assertThat(QuoteRequestRules.choicesAgain(40, 50)).containsExactly(WhenAsked.REPLACE, WhenAsked.ADD);
        assertThat(QuoteRequestRules.choicesAgain(MAX, 1)).containsExactly(WhenAsked.REPLACE);
        assertThat(QuoteRequestRules.choicesAgain(MAX, MAX)).as("no int overflow").isEqualTo(List.of(WhenAsked.REPLACE));
    }

    @Test
    void separateIsNeverACartonsRuleOnTheSameRequest() {
        assertThatThrownBy(() -> QuoteRequestRules.askedAgain(40, 50, WhenAsked.SEPARATE, "lines[0]."))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void severalDeliveryDatesAreCheckedOrderedAndStartWithTheDate() {
        LocalDate today = LocalDate.of(2026, 12, 4);
        DesiredDelivery asked = DesiredDelivery.asked(today.plusDays(3),
                List.of(today.plusDays(20), today.plusDays(3), today.plusDays(10)), today, "");
        assertThat(asked.dates()).containsExactly(today.plusDays(3), today.plusDays(10), today.plusDays(20));
        assertThat(asked.date()).isEqualTo(today.plusDays(3));
        assertThat(DesiredDelivery.asked(today.plusDays(3), List.of(), today, "").datesOrNull())
                .as("one date: no list").isNull();
        assertThat(QuoteRequestRules.desiredDates(today.plusDays(3), List.of(today.plusDays(3)), today, ""))
                .as("a list of the one date: no list").isEmpty();

        BusinessException refused = catchThrowableOfType(BusinessException.class,
                () -> QuoteRequestRules.desiredDates(today.plusDays(3),
                        Arrays.asList(today.plusDays(3), null, today.minusDays(1), today.plusDays(3)), today, ""));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused.fieldErrors()).extracting(e -> e.field()).containsExactly("desiredDeliveryDates[1]",
                "desiredDeliveryDates[2]", "desiredDeliveryDates[3]");

        List<LocalDate> many = new ArrayList<>();
        for (int i = 0; i < QuoteRequestRules.MAX_DESIRED_DATES + 1; i++) {
            many.add(today.plusDays(i));
        }
        assertThatThrownBy(() -> QuoteRequestRules.desiredDates(today, many, today, "quoteRequest."))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.fieldErrors())
                        .extracting(f -> f.field()).containsExactly("quoteRequest.desiredDeliveryDates"));
        assertThat(QuoteRequestRules.desiredDates(today, many.subList(0, 20), today, "")).hasSize(20);
    }
}
