package com.stockflow.customer.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.cache.CacheNames;
import com.stockflow.common.http.HttpClientProperties;
import com.stockflow.common.http.RestClientFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;

/**
 * Goong's place API, as two calls (kltn-docs 18 BR-13):
 * <ul>
 *   <li>{@code GET /Place/AutoComplete?api_key=&input=&limit=} - answers {@code {status, predictions: [{description,
 *       place_id}]}}; checked against Goong with a real key on 01/12/2026.</li>
 *   <li>{@code GET /Place/Detail?api_key=&place_id=} - the picked suggestion's address and point (path and parameter as
 *       Goong's own JS SDK @goongmaps/goong-sdk 1.0.7 calls them; https://docs.goong.io/rest/place/#get-place-detail-by-id).
 *       Read as {@code result.formatted_address} and {@code result.geometry.location.{lat,lng}} - the shape of Goong's
 *       geocode answer, checked with a real key - and, when present, {@code result.compound.{province,commune}}.
 *       <b>The detail answer has not been checked against Goong yet</b>: an answer without a point is no place, so a
 *       different shape fails safe (the person types the address by hand).</li>
 * </ul>
 *
 * <p>An answer is cached only when Goong gave one ({@code OK}, or {@code ZERO_RESULTS}); anything else - an error
 * status, a 4xx/5xx, a timeout, a body that is not JSON - throws {@link GoongUnavailable}, which the cache does not
 * keep, so an outage is not remembered for ten minutes. The key travels in the query string as Goong requires; the
 * outbound log writes the path only, and nothing here writes an exception's message, which carries the full URL.</p>
 */
@Component
class GoongClient {

    static final String SERVICE = "goong";
    /** Goong's default and our list's length. */
    static final int LIMIT = 5;

    private final RestClient http;
    private final GoongProperties properties;
    private final ObjectMapper json;

    GoongClient(RestClientFactory clients, HttpClientProperties httpProperties, GoongProperties properties,
                ObjectMapper json) {
        // Its own read timeout, as ViettelSInvoiceClient: the shared 10 s is far longer than a person typing waits.
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(httpProperties.connectTimeout()).build());
        requests.setReadTimeout(properties.readTimeout());
        this.http = clients.forService(SERVICE, properties.baseUrl()).requestFactory(requests).build();
        // Both caches must be ones CacheNames configures: an unlisted name gets the short unreviewed default TTL. Read
        // at run time on purpose - the annotations' constants are inlined, so this is also what ArchitectureTest's
        // cachesAreNamedByConstant sees of CacheNames.
        if (!CacheNames.ttls().keySet().containsAll(List.of(CacheNames.ADDRESS_SUGGESTIONS,
                CacheNames.ADDRESS_SUGGESTION_PLACES))) {
            throw new IllegalStateException("The address suggestion caches have no TTL in CacheNames");
        }
        this.properties = properties;
        this.json = json;
    }

    /** Thrown for every way Goong did not answer; never cached. */
    static final class GoongUnavailable extends RuntimeException {
        GoongUnavailable(String why) {
            super(why, null, false, false);
        }
    }

    /**
     * @param key   the text as the cache knows it (lower case): two people typing the same address share an answer
     * @param input the text as Goong is asked it (as typed, spaces tidied)
     */
    @Cacheable(cacheNames = CacheNames.ADDRESS_SUGGESTIONS, key = "#key")
    public List<AddressSuggestion> autocomplete(String key, String input) {
        JsonNode body = get("/Place/AutoComplete", "input", input);
        List<AddressSuggestion> found = new ArrayList<>();
        JsonNode predictions = body.path("predictions");
        if (predictions.isArray()) {
            for (JsonNode prediction : predictions) {
                String placeId = text(prediction, "place_id");
                String description = text(prediction, "description");
                if (placeId != null && description != null && found.size() < LIMIT) {
                    found.add(new AddressSuggestion(placeId, description));
                }
            }
        }
        return List.copyOf(found);
    }

    /** @return null when Goong knows no such place, or names one without a point */
    @Cacheable(cacheNames = CacheNames.ADDRESS_SUGGESTION_PLACES, key = "#placeId", unless = "#result == null")
    public AddressSuggestionPlace detail(String placeId) {
        JsonNode result = get("/Place/Detail", "place_id", placeId).path("result");
        JsonNode location = result.path("geometry").path("location");
        if (!location.path("lat").isNumber() || !location.path("lng").isNumber()) {
            return null;
        }
        JsonNode compound = result.path("compound");
        return new AddressSuggestionPlace(text(result, "formatted_address"),
                new BigDecimal(location.get("lat").asText()), new BigDecimal(location.get("lng").asText()),
                text(compound, "province"), text(compound, "commune"));
    }

    /** One call; the answer's {@code status} must be OK or ZERO_RESULTS (an empty answer). */
    private JsonNode get(String path, String parameter, String value) {
        String text;
        try {
            text = http.get()
                    .uri(uri -> {
                        uri.path(path).queryParam("api_key", properties.apiKey()).queryParam(parameter, value);
                        if ("input".equals(parameter)) {
                            uri.queryParam("limit", LIMIT);
                        }
                        return uri.build();
                    })
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientException noAnswer) {
            // The class only: the message of a RestClientException quotes the URL, key included.
            throw new GoongUnavailable(noAnswer.getClass().getSimpleName());
        }
        JsonNode body;
        try {
            body = text == null ? null : json.readTree(text);
        } catch (IOException notJson) {
            throw new GoongUnavailable("answer is not JSON");
        }
        String status = body == null ? null : text(body, "status");
        if ("OK".equals(status) || "ZERO_RESULTS".equals(status)) {
            return body;
        }
        throw new GoongUnavailable("status " + status);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asText().strip();
        return value.isEmpty() ? null : value;
    }
}
