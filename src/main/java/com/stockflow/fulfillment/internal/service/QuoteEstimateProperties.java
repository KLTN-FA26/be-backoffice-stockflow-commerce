package com.stockflow.fulfillment.internal.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * How much the Sales shipping estimate of a quote may search (HOP-DONG-API-2 SE2, B1.5; QUYET-DINH C4), bound from
 * {@code stockflow.fulfillment.load-planning.quote-estimate-*}. Sales ask while they price an offer, so each vehicle
 * type gets a far smaller search than a real load plan ({@code solver-budget}), a real time cap of its own, and only a
 * few active types are tried, all at once: the answer comes in about the time of one type.
 *
 * <p>The few tried are those likely to cost the business least for the cartons asked about (owner decision, QUYET-DINH
 * B9): the business hires its own vehicles, so the estimate must show what is cheapest, not the lightest types - four
 * pickups and small trucks made a large quote's figure meaningless. {@code QuoteShippingEstimatorService#candidates}
 * ranks them by a lower bound of vehicles times the rental price.</p>
 *
 * @param quoteEstimateBudget          the planner's work budget per vehicle type (counted in work, so the same on any
 *                                     machine; see {@code LoadPlanRequest#budget})
 * @param quoteEstimateWallLimit       the real time cap per vehicle type: past it the planner returns the best it has,
 *                                     flagged {@code budgetExhausted}
 * @param quoteEstimateMaxVehicleTypes how many active vehicle types are tried, the likely cheapest first
 */
@ConfigurationProperties(prefix = "stockflow.fulfillment.load-planning")
public record QuoteEstimateProperties(@DefaultValue("PT2S") Duration quoteEstimateBudget,
                                      @DefaultValue("PT3S") Duration quoteEstimateWallLimit,
                                      @DefaultValue("4") int quoteEstimateMaxVehicleTypes) {

    public QuoteEstimateProperties {
        if (quoteEstimateBudget == null || quoteEstimateBudget.isNegative() || quoteEstimateBudget.isZero()) {
            throw new IllegalArgumentException("stockflow.fulfillment.load-planning.quote-estimate-budget must be "
                    + "positive");
        }
        if (quoteEstimateWallLimit == null || quoteEstimateWallLimit.isNegative() || quoteEstimateWallLimit.isZero()) {
            throw new IllegalArgumentException("stockflow.fulfillment.load-planning.quote-estimate-wall-limit must be "
                    + "positive");
        }
        if (quoteEstimateMaxVehicleTypes < 1) {
            throw new IllegalArgumentException("stockflow.fulfillment.load-planning.quote-estimate-max-vehicle-types "
                    + "must be at least 1");
        }
    }
}
