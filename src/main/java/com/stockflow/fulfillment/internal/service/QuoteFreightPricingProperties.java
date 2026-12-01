package com.stockflow.fulfillment.internal.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * How much of the shared estimator pool one quote's shipping budget may take (shipping fee plan 2026-12-01,
 * HOP-DONG-API §1.3, review fix 2026-12-01), bound from {@code stockflow.fulfillment.quote-freight.*}.
 *
 * <p>Every {@code /budget} call of every salesperson plans on the one estimator pool of
 * {@link QuoteShippingEstimatorService}, which holds two sets of every vehicle type at once. A bound per call let two
 * salespeople queue four sets on it, each plan waiting past its patience and coming back cut off; so the bound is one,
 * shared by every call, and each call has a deadline and a cap on what it may ask for.</p>
 *
 * @param concurrentCompositions how many distinct batch compositions are planned at once across every call: the
 *                               estimator pool's capacity in sets (two sets of every type) by default
 * @param deadline               how long one call may spend planning, waiting for a slot included; the batches not
 *                               planned by then are {@code NOT_PRICED / TIMED_OUT}
 * @param maxCompositions        how many distinct compositions one call may plan; the batches of the others are
 *                               {@code NOT_PRICED / TOO_MANY_COMPOSITIONS}, so one quote of many batches cannot hold
 *                               the pool for everybody
 */
@ConfigurationProperties(prefix = "stockflow.fulfillment.quote-freight")
public record QuoteFreightPricingProperties(@DefaultValue("2") int concurrentCompositions,
                                            @DefaultValue("PT20S") Duration deadline,
                                            @DefaultValue("6") int maxCompositions) {

    /** The defaults, for the code paths built without Spring (tests). */
    public static final QuoteFreightPricingProperties DEFAULTS =
            new QuoteFreightPricingProperties(2, Duration.ofSeconds(20), 6);

    public QuoteFreightPricingProperties {
        if (concurrentCompositions < 1) {
            throw new IllegalArgumentException("stockflow.fulfillment.quote-freight.concurrent-compositions must be at "
                    + "least 1");
        }
        if (deadline == null || deadline.isNegative() || deadline.isZero()) {
            throw new IllegalArgumentException("stockflow.fulfillment.quote-freight.deadline must be positive");
        }
        if (maxCompositions < 1) {
            throw new IllegalArgumentException("stockflow.fulfillment.quote-freight.max-compositions must be at least 1");
        }
    }
}
