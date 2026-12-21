package com.stockflow.order.internal.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * The day a quote reads its VAT rates on ({@link TaxRates#onDay}; kltn-docs 14 BR-21, owner decision 21/12/2026): the
 * delivery day of the last batch its pricing request asks for - the last of its delivery dates, or its requested
 * delivery date when it names no list - and today when the quote has no request or the request no date.
 *
 * <p>Why the delivery day and not the day the offer is drawn up: the e-invoice takes the rate of the day the goods are
 * delivered, so a quote drawn in December 2026 for goods delivered in March 2027 would have promised the 8% of the
 * reduction (NĐ 174/2025, through 31/12/2026) while every invoice of it says 10%. Reading the rate on the delivery
 * day makes the quote, its order and its contract say what the invoices will. Lines, their carton surcharges and the
 * fees all read this one day, because {@code check_order_carton_surcharges} wants a surcharge at its line's rate.
 *
 * <p>Accepted limitation: a quote keeps one rate per line and per fee, so a quote whose batches straddle a rate change
 * (one in December 2026, one in March 2027) carries the last batch's rate for all of them; the earlier batch's
 * invoice then takes the rate of its own day and is flagged {@code TAX_RATE_DIFFERS_FROM_CONTRACT} for the
 * accountant, as is any delivery the contract's schedule later moves across a change - nothing is re-rated after the
 * offer is drawn. A delivery day already past never reads a rate earlier than today's.
 */
public final class QuoteTaxDay {

    private QuoteTaxDay() {
    }

    /**
     * @param request the pricing request the offer is drawn from; null for a quote without one
     * @param today   today's business day (Vietnam)
     * @return the day whose rates the offer's lines and fees copy
     */
    public static LocalDate of(PricingRequest request, LocalDate today) {
        Objects.requireNonNull(today, "today");
        if (request == null) {
            return today;
        }
        return of(request.deliveryDates(), request.requestedDeliveryDate(), today);
    }

    /** The rule on its own facts: the last delivery date, else the requested one, else today; never before today. */
    public static LocalDate of(List<LocalDate> deliveryDates, LocalDate requestedDeliveryDate, LocalDate today) {
        Objects.requireNonNull(today, "today");
        LocalDate day = deliveryDates != null && !deliveryDates.isEmpty() ? deliveryDates.getLast()
                : requestedDeliveryDate;
        return day == null || day.isBefore(today) ? today : day;
    }
}
