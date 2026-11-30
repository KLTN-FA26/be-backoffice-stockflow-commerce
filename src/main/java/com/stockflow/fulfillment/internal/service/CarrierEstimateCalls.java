package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.cache.CacheNames;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The carrier's estimate call, cached (kltn-docs 09 BR-30). A bean of its own so that {@link CarrierEstimates} goes
 * through the cache proxy (a call to oneself would bypass it), and so that a failed call - thrown, never returned - is
 * never cached: a refusal or a timeout is asked again next time.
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
    public List<CarrierBookingGateway.ServiceEstimate> estimate(String key, CarrierBookingGateway.Caller caller,
                                                                CarrierBookingGateway.EstimateRequest request) {
        return List.copyOf(gateway.estimate(caller, request));
    }
}
