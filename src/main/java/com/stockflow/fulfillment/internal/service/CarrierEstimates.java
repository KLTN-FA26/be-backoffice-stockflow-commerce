package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * An API carrier's price for a route, per service code (kltn-docs 09 BR-30): points, codes and a pickup time in, one
 * estimate per code out. Built for the booking dialog (WF04) and meant to be reused as is by the quote's shipping
 * estimate (WF02, later): it knows nothing of loads, plans or orders.
 *
 * <p>Called with no transaction open, as every carrier call. No retry beyond the gateway's own once-more on 401, and
 * one more here: when the carrier refuses the whole call - Ahamove may refuse every code for one bad one - and a
 * {@code preferred} code was among several, that code is asked alone, so the row that matters (the planned vehicle)
 * still gets a price or its own reason. A call that got no answer is not retried: the dispatcher would wait twice.</p>
 *
 * <p>The carrier keeps no quote and its price moves (weather, peak hours, holidays). It is never a customer price
 * (14 BR-20): a quote's shipping budget is built from it with a contingency (VC-4, VC-5), never shown to the customer.
 * A booking through the API records the planned vehicle's estimate at booking time, less its VAT, as what the trip
 * cost (VC-11) - read through the cache, so it is the figure the booking dialog showed; nothing else stores it.</p>
 */
@Service
public class CarrierEstimates {

    /** The pickup time is rounded to this for the cache: a few minutes either way prices the same. */
    static final Duration TIME_BUCKET = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(CarrierEstimates.class);

    private final CarrierEstimateCalls calls;
    private final CarrierSecrets secrets;
    private final Clock clock;

    CarrierEstimates(CarrierEstimateCalls calls, CarrierSecrets secrets, Clock clock) {
        this.calls = calls;
        this.secrets = secrets;
        this.clock = clock;
    }

    /**
     * The estimates, or why there are none.
     *
     * @param estimates  one per code asked, in order; empty when the whole call failed and nothing could be priced
     * @param callFailed the whole call's failure (refused or unanswered), else null - set too when the single-code retry
     *                   priced the preferred code
     */
    public record Result(List<CarrierBookingGateway.ServiceEstimate> estimates,
                         CarrierBookingGateway.CarrierCallFailed callFailed) {
        public boolean available() {
            return !estimates.isEmpty();
        }
    }

    /**
     * @param route     the points as the booking sends them ({@link BookingRoutes})
     * @param codes     the service codes to price; duplicates are asked once
     * @param orderTime the pickup time; null: now
     * @param preferred the code asked alone when the carrier refuses the whole call; null: none
     */
    public Result estimate(CarrierJpaEntity carrier, List<CarrierBookingGateway.Stop> route, List<String> codes,
                           Instant orderTime, String preferred) {
        List<String> unique = List.copyOf(new LinkedHashSet<>(codes));
        CarrierBookingGateway.Caller caller = secrets.caller(carrier, null);
        try {
            return new Result(ask(carrier, caller, route, unique, orderTime), null);
        } catch (CarrierBookingGateway.CarrierCallFailed failed) {
            log.warn("Estimate at carrier {} failed for {} code(s): {}", carrier.getCode(), unique.size(),
                    failed.getMessage());
            if (!failed.answered() || preferred == null || unique.size() < 2 || !unique.contains(preferred)) {
                return new Result(List.of(), failed);
            }
            try {
                CarrierBookingGateway.ServiceEstimate alone = ask(carrier, caller, route, List.of(preferred),
                        orderTime).get(0);
                List<CarrierBookingGateway.ServiceEstimate> rows = new ArrayList<>();
                for (String code : unique) {
                    rows.add(code.equals(preferred) ? alone
                            : CarrierBookingGateway.ServiceEstimate.refused(code, failed.code(), failed.getMessage()));
                }
                return new Result(rows, failed);
            } catch (CarrierBookingGateway.CarrierCallFailed again) {
                log.warn("Estimate at carrier {} failed for {} alone: {}", carrier.getCode(), preferred,
                        again.getMessage());
                return new Result(List.of(), again);
            }
        }
    }

    private List<CarrierBookingGateway.ServiceEstimate> ask(CarrierJpaEntity carrier, CarrierBookingGateway.Caller caller,
                                                            List<CarrierBookingGateway.Stop> route, List<String> codes,
                                                            Instant orderTime) {
        CarrierBookingGateway.EstimateRequest request = new CarrierBookingGateway.EstimateRequest(orderTime, route,
                codes);
        return calls.estimate(keyOf(carrier, caller, request, clock.instant()), caller, request).items();
    }

    /**
     * The cache key: carrier, environment, a digest of the points (their coordinates included: the same text with a
     * point picked since is priced again) and codes, and the pickup time rounded to
     * {@link #TIME_BUCKET} ("now" is its own bucket of the current time). Never the API key.
     */
    static String keyOf(CarrierJpaEntity carrier, CarrierBookingGateway.Caller caller,
                        CarrierBookingGateway.EstimateRequest request, Instant now) {
        StringBuilder what = new StringBuilder();
        for (CarrierBookingGateway.Stop stop : request.route()) {
            what.append(stop.address()).append('|').append(stop.name()).append('|').append(stop.phone()).append('|')
                    .append(stop.trackingNumber()).append('|').append(GeoPoint.latitudeOf(stop.geo())).append('|')
                    .append(GeoPoint.longitudeOf(stop.geo())).append('\n');
        }
        what.append(String.join(",", request.serviceCodes()));
        Instant at = request.orderTime() == null ? now : request.orderTime();
        long bucket = at.getEpochSecond() / TIME_BUCKET.toSeconds();
        return carrier.getId() + "|" + caller.environment() + "|" + sha256(what.toString()) + "|" + bucket;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
