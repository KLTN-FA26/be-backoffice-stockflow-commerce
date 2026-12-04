package com.stockflow.customer.internal.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Goong's place API (rsapi.goong.io), behind the address suggestions of kltn-docs 18 BR-13.
 *
 * <p>No key, no feature: the suggestion endpoints answer an empty list and every address input behaves as a plain text
 * field. The application starts either way - an optional helper for typing addresses must never stop it.</p>
 *
 * @param apiKey      {@code GOONG_API_KEY}; sent only from this server, never to a browser, never written to a log
 * @param baseUrl     Goong's REST host
 * @param readTimeout short on purpose: the person is typing, and a slow suggestion is worth less than none (they keep
 *                    typing by hand)
 * @param distanceVehicle the vehicle Goong's distance matrix routes for (pricing plan 2026-12-03 section 2.2): goods go
 *                    by truck, whose roads differ from a motorbike's in a city
 */
@ConfigurationProperties(prefix = "stockflow.geo.goong")
public record GoongProperties(@DefaultValue("") String apiKey,
                              @DefaultValue("https://rsapi.goong.io") String baseUrl,
                              @DefaultValue("PT3S") Duration readTimeout,
                              @DefaultValue("truck") String distanceVehicle) {

    public GoongProperties {
        if (readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("stockflow.geo.goong.read-timeout must be positive");
        }
        if (distanceVehicle == null || distanceVehicle.isBlank()) {
            throw new IllegalArgumentException("stockflow.geo.goong.distance-vehicle must be named");
        }
    }

    /** Whether a key is configured; without one nothing is asked of Goong. */
    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }
}
