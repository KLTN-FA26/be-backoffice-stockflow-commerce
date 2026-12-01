package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.stockflow.common.cache.CacheNames;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * The carrier's estimate call, cached (kltn-docs 09 BR-30). A bean of its own so that {@link CarrierEstimates} goes
 * through the cache proxy (a call to oneself would bypass it), and so that a failed call - thrown, never returned - is
 * never cached: a refusal or a timeout is asked again next time.
 *
 * <p>The cached value is {@link Estimates}, a plain class, not the list: the cache's mapper writes a type id only for
 * non-final types ({@code CacheConfig.cacheObjectMapper}), so a {@code List.copyOf} list of records would be read back
 * as maps and every call would miss. {@code FakeAhamoveIntegrationTest} asks twice against Redis.</p>
 */
@Component
class CarrierEstimateCalls {

    private final CarrierBookingGateway gateway;

    CarrierEstimateCalls(CarrierBookingGateway gateway) {
        this.gateway = gateway;
        // The annotation's constant is inlined by javac: read CacheNames at run time so a cache that lost its TTL fails
        // startup (and ArchitectureTest.cachesAreNamedByConstant sees the reference).
        if (!CacheNames.ttls().containsKey(CacheNames.CARRIER_ESTIMATES)) {
            throw new IllegalStateException("The carrier estimate cache has no TTL in CacheNames");
        }
    }

    /**
     * @param key the carrier, its environment, the points, the codes and the pickup time rounded to five minutes -
     *            {@link CarrierEstimates#keyOf}; the caller (and its key) is not part of it
     */
    @Cacheable(cacheNames = CacheNames.CARRIER_ESTIMATES, key = "#key")
    public Estimates estimate(String key, CarrierBookingGateway.Caller caller,
                              CarrierBookingGateway.EstimateRequest request) {
        return new Estimates(gateway.estimate(caller, request));
    }

    /** One answer of the carrier, as the cache keeps it: a class with a typed field, so it is read back as written. */
    static class Estimates {

        /** An {@code ArrayList}, which the cache can read back; {@code List.copyOf}'s class it cannot build. */
        @JsonProperty("items")
        private final ArrayList<CarrierBookingGateway.ServiceEstimate> items;

        @JsonCreator
        Estimates(@JsonProperty("items") List<CarrierBookingGateway.ServiceEstimate> items) {
            this.items = items == null ? new ArrayList<>() : new ArrayList<>(items);
        }

        List<CarrierBookingGateway.ServiceEstimate> items() {
            return List.copyOf(items);
        }
    }
}
