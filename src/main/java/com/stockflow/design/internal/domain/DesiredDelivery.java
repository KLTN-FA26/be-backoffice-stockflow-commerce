package com.stockflow.design.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.LocalDate;
import java.util.List;

/**
 * When the customer would like the goods of a quote request delivered (kltn-docs 12 §4.11; plan 2 of 2026-12-04,
 * section C): one date, the first delivery's, and - when they want several deliveries - every date, ascending, the first
 * one being {@code date}. A suggestion for Sales only: nothing is scheduled from it; the contract's schedule is the
 * agreement. Stated in the table too ({@code ck_dpqr_desired_dates}).
 *
 * @param date  the first delivery's date; null when none was asked
 * @param dates every date when several were asked, ascending, at most {@link QuoteRequestRules#MAX_DESIRED_DATES};
 *              empty otherwise
 * @param batchCount how many deliveries they would like (quote rework 2026-12-18, HOP-DONG-API §10), 1 to
 *              {@link #MAX_BATCHES}; with two or more dates their count, filled in when not given; null when not asked.
 *              Stated in the table too ({@code ck_design_project_quote_request_batches})
 */
public record DesiredDelivery(LocalDate date, List<LocalDate> dates, Integer batchCount) {

    /** The most deliveries a pricing request splits into ({@code ck_design_project_quote_request_batch_count}). */
    public static final int MAX_BATCHES = 20;

    /** Nothing asked. */
    public static final DesiredDelivery NONE = new DesiredDelivery(null, List.of(), null);

    public DesiredDelivery {
        dates = dates == null ? List.of() : List.copyOf(dates);
        if (!dates.isEmpty() && !dates.getFirst().equals(date)) {
            throw new IllegalArgumentException("The first desired delivery date is the date asked");
        }
        if (dates.size() >= 2 && batchCount == null) {
            batchCount = dates.size();
        }
        if (batchCount != null && (batchCount < 1 || batchCount > MAX_BATCHES
                || dates.size() >= 2 && batchCount != dates.size())) {
            throw new IllegalArgumentException("A batch count is 1 to " + MAX_BATCHES + " and the count of the dates");
        }
    }

    /** With no batch count asked: the count of the dates when several. */
    public DesiredDelivery(LocalDate date, List<LocalDate> dates) {
        this(date, dates, null);
    }

    /** One date, or none. */
    public static DesiredDelivery of(LocalDate date) {
        return new DesiredDelivery(date, List.of());
    }

    /**
     * As the customer asked it: {@code date} and {@code dates}, checked and ordered by
     * {@link QuoteRequestRules#desiredDates}; with dates, the first of them is the date.
     *
     * @param field where the request sits in the body, as {@link QuoteRequestRules#requireValid} takes it
     * @throws com.stockflow.common.error.BusinessException 400 {@code VALIDATION_FAILED} naming each date at fault
     */
    public static DesiredDelivery asked(LocalDate date, List<LocalDate> dates, LocalDate today, String field) {
        return asked(date, dates, null, today, field);
    }

    /**
     * {@link #asked(LocalDate, List, LocalDate, String)} with the number of deliveries they would like.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} on {@code desiredBatchCount} for a count out of 1 to
     *         {@link #MAX_BATCHES}, or other than the count of two or more dates
     */
    public static DesiredDelivery asked(LocalDate date, List<LocalDate> dates, Integer batchCount, LocalDate today,
                                        String field) {
        List<LocalDate> ordered = QuoteRequestRules.desiredDates(date, dates, today, field);
        requireBatchCount(batchCount, ordered.size(), field);
        return ordered.isEmpty() ? new DesiredDelivery(date, List.of(), batchCount)
                : new DesiredDelivery(ordered.getFirst(), ordered, batchCount);
    }

    /** The batch count's own check, for a caller collecting every fault ({@code field} as above). */
    public static void requireBatchCount(Integer batchCount, int dateCount, String field) {
        if (batchCount == null) {
            return;
        }
        String message = batchCount < 1 || batchCount > MAX_BATCHES ? "1 to " + MAX_BATCHES + " deliveries"
                : dateCount >= 2 && batchCount != dateCount ? "as many deliveries as the dates suggested (" + dateCount
                + ")" : null;
        if (message != null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "desiredBatchCount: " + message,
                    List.of(new FieldError(field + "desiredBatchCount", message, "Range")));
        }
    }

    /** Whether the customer said anything about when: a request asked again without it keeps what it had. */
    public boolean given() {
        return date != null || !dates.isEmpty() || batchCount != null;
    }

    /** The dates for a response: null when several were not asked, so the field is left out. */
    public List<LocalDate> datesOrNull() {
        return dates.isEmpty() ? null : dates;
    }
}
