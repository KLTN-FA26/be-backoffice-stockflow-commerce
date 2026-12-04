package com.stockflow.design.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.time.LocalDate;
import java.util.List;

/**
 * What a customer's quote request asks, line by line (kltn-docs 12 §4.11, BR-25; 16 §4.2 step 5): since 2026-12-01 a
 * quote is asked only over a design project ({@code DesignProjectQuoteRequestService}), and these are its lines' and
 * its delivery date's rules. The lower bounds are stated in the tables too
 * ({@code ck_design_project_quote_request_line_cartons}, {@code ck_design_project_quote_request_delivery_date});
 * {@link #MAX_CARTONS} is a guard of the service's alone.
 */
public final class QuoteRequestRules {

    /** The most cartons one request asks: no order is near it; it keeps a slip of the keyboard out of the sales list. */
    public static final int MAX_CARTONS = 1_000_000;

    private QuoteRequestRules() {
    }

    /**
     * What a customer asks: a whole number of cartons, at least one - a suggestion the quote need not follow (14
     * BR-22) - and, if any, a delivery date not before {@code today} in Vietnam.
     *
     * @param field where the request sits in the body ({@code ""}, or {@code "quoteRequest."} in a submission), so a
     *              refusal names the field as the client sent it
     */
    public static void requireValid(int cartons, LocalDate desiredDeliveryDate, LocalDate today, String field) {
        if (cartons < 1 || cartons > MAX_CARTONS) {
            throw invalid(field + "cartons", "cartons must be from 1 to " + MAX_CARTONS, "Range",
                    "refusal.design.cartonsRange", MAX_CARTONS);
        }
        if (desiredDeliveryDate != null && desiredDeliveryDate.isBefore(today)) {
            throw invalid(field + "desiredDeliveryDate", "desiredDeliveryDate must be today or later",
                    "FutureOrPresent", "refusal.design.desiredDatePast");
        }
    }

    /**
     * The cartons a design already on the open request of the same delivery address takes when it is asked again
     * (flow audit 2026-12-03 §3.2, rule 1): the same cartons asked again with no choice, or with REPLACE, change nothing
     * - a second click - and an explicit ADD adds them; other cartons take the customer's choice. Never SEPARATE: that
     * address has one open request, which the caller refuses.
     *
     * @return the cartons the line takes, or null when the customer must choose first
     * @throws BusinessException 400 on {@code field + "cartons"} when ADD goes over {@link #MAX_CARTONS}
     */
    public static Integer askedAgain(int cartonsNow, int cartonsAsked, WhenAsked choice, String field) {
        if (choice == WhenAsked.SEPARATE) {
            throw new IllegalArgumentException("SEPARATE is refused on the request of the same address");
        }
        if (choice == WhenAsked.ADD) {
            long sum = (long) cartonsNow + cartonsAsked;
            if (sum > MAX_CARTONS) {
                throw invalid(field + "cartons", "cartons added must stay at most " + MAX_CARTONS, "Range",
                        "refusal.design.cartonsRange", MAX_CARTONS);
            }
            return (int) sum;
        }
        if (choice == WhenAsked.REPLACE || cartonsNow == cartonsAsked) {
            return cartonsAsked;
        }
        return null;
    }

    /** The choices a design already on the request of the same address may take: ADD only while it stays in range. */
    public static java.util.List<WhenAsked> choicesAgain(int cartonsNow, int cartonsAsked) {
        return (long) cartonsNow + cartonsAsked <= MAX_CARTONS ? java.util.List.of(WhenAsked.REPLACE, WhenAsked.ADD)
                : java.util.List.of(WhenAsked.REPLACE);
    }

    private static BusinessException invalid(String field, String message, String code, String key,
                                              Object... arguments) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(FieldError.localized(field, message, code, key, arguments)), java.util.Map.of(), key, arguments);
    }
}
