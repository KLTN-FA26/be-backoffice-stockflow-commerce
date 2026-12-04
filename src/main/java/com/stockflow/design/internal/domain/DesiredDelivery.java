package com.stockflow.design.internal.domain;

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
 */
public record DesiredDelivery(LocalDate date, List<LocalDate> dates) {

    /** Nothing asked. */
    public static final DesiredDelivery NONE = new DesiredDelivery(null, List.of());

    public DesiredDelivery {
        dates = dates == null ? List.of() : List.copyOf(dates);
        if (!dates.isEmpty() && !dates.getFirst().equals(date)) {
            throw new IllegalArgumentException("The first desired delivery date is the date asked");
        }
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
        List<LocalDate> ordered = QuoteRequestRules.desiredDates(date, dates, today, field);
        return ordered.isEmpty() ? of(date) : new DesiredDelivery(ordered.getFirst(), ordered);
    }

    /** Whether the customer said anything about when: a request asked again without it keeps what it had. */
    public boolean given() {
        return date != null || !dates.isEmpty();
    }

    /** The dates for a response: null when several were not asked, so the field is left out. */
    public List<LocalDate> datesOrNull() {
        return dates.isEmpty() ? null : dates;
    }
}
