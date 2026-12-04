package com.stockflow.customer.internal.service;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Goong's REST API: the place API as two calls (kltn-docs 18 BR-13), and the distance matrix as one
 * ({@link #roadMetres}, pricing plan 2026-12-03 section 2.2):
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
 *
 * <h2>Why the cached values are {@link Suggestions} and {@link Place}, not a list and a record</h2>
 *
 * <p>The cache's mapper writes a type id only for a non-final type ({@code CacheConfig.cacheObjectMapper},
 * {@code DefaultTyping.NON_FINAL}). A record is final and {@code List.copyOf} is a final JDK class, so either, cached
 * as such, is written with no {@code @class}; read back against {@code Object} it is a map or a list of maps, the
 * proxy's cast fails, and every call goes to Goong again. A plain class does get its type id, and its fields are typed,
 * so the records inside are read back as records. {@code GoongClientCacheIntegrationTest} asks twice against Redis.</p>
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
    public Suggestions autocomplete(String key, String input) {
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
        return new Suggestions(found);
    }

    /** @return null when Goong knows no such place, or names one without a point */
    @Cacheable(cacheNames = CacheNames.ADDRESS_SUGGESTION_PLACES, key = "#placeId", unless = "#result == null")
    public Place detail(String placeId) {
        JsonNode result = get("/Place/Detail", "place_id", placeId).path("result");
        JsonNode location = result.path("geometry").path("location");
        if (!location.path("lat").isNumber() || !location.path("lng").isNumber()) {
            return null;
        }
        JsonNode compound = result.path("compound");
        return new Place(new AddressSuggestionPlace(text(result, "formatted_address"),
                new BigDecimal(location.get("lat").asText()), new BigDecimal(location.get("lng").asText()),
                text(compound, "province"), text(compound, "commune")));
    }

    /** Goong's suggestions for one text, as the cache keeps them: a class, so the cache writes its type (above). */
    static class Suggestions {

        /** An {@code ArrayList}, which the cache can read back; {@code List.copyOf}'s class it cannot build. */
        @JsonProperty("items")
        private final ArrayList<AddressSuggestion> items;

        @JsonCreator
        Suggestions(@JsonProperty("items") List<AddressSuggestion> items) {
            this.items = items == null ? new ArrayList<>() : new ArrayList<>(items);
        }

        List<AddressSuggestion> items() {
            return List.copyOf(items);
        }
    }

    /** A picked suggestion's place, as the cache keeps it: a class, so the cache writes its type (above). */
    static class Place {

        @JsonProperty("place")
        private final AddressSuggestionPlace place;

        @JsonCreator
        Place(@JsonProperty("place") AddressSuggestionPlace place) {
            this.place = place;
        }

        AddressSuggestionPlace place() {
            return place;
        }
    }

    /**
     * The road distance in metres from {@code from} to {@code to} by Goong's distance matrix (pricing plan 2026-12-03
     * section 2.2): {@code GET /DistanceMatrix?api_key=&origins=lat,lng&destinations=lat,lng&vehicle=}, read as
     * {@code rows[0].elements[0].distance.value} where that element's {@code status} is OK. Path, parameters and shape as
     * Goong's REST documentation gives them (https://docs.goong.io/rest/distance_matrix/); <b>not yet checked against
     * Goong with a real key</b>. Any other shape - no element, an element not OK, no number - answers -1, "no route",
     * which the caller treats as no distance, so a different shape fails safe (Sales choose the band by hand).
     *
     * <p>Not cached here: the order module keeps each pair it was answered ({@code ordering.freight_road_distance}).</p>
     *
     * @throws GoongUnavailable for every way Goong did not answer
     */
    public int roadMetres(BigDecimal fromLatitude, BigDecimal fromLongitude, BigDecimal toLatitude,
                          BigDecimal toLongitude) {
        JsonNode body = call("/DistanceMatrix", Map.of(
                "origins", fromLatitude.toPlainString() + "," + fromLongitude.toPlainString(),
                "destinations", toLatitude.toPlainString() + "," + toLongitude.toPlainString(),
                "vehicle", properties.distanceVehicle()));
        String status = text(body, "status");
        if (status != null && !"OK".equals(status)) {
            throw new GoongUnavailable("status " + status);
        }
        JsonNode element = body.path("rows").path(0).path("elements").path(0);
        JsonNode metres = element.path("distance").path("value");
        if (!"OK".equals(text(element, "status")) || !metres.isNumber() || metres.asLong() < 0
                || metres.asLong() > Integer.MAX_VALUE) {
            return -1;
        }
        return (int) metres.asLong();
    }

    /** One call; the answer's {@code status} must be OK or ZERO_RESULTS (an empty answer). */
    private JsonNode get(String path, String parameter, String value) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put(parameter, value);
        if ("input".equals(parameter)) {
            parameters.put("limit", LIMIT);
        }
        JsonNode body = call(path, parameters);
        String status = text(body, "status");
        if ("OK".equals(status) || "ZERO_RESULTS".equals(status)) {
            return body;
        }
        throw new GoongUnavailable("status " + status);
    }

    /** One call with the key; any answer that is JSON, whatever its status. */
    private JsonNode call(String path, Map<String, Object> parameters) {
        String text;
        try {
            text = http.get()
                    .uri(uri -> {
                        uri.path(path).queryParam("api_key", properties.apiKey());
                        parameters.forEach(uri::queryParam);
                        return uri.build();
                    })
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientException noAnswer) {
            // The class only: the message of a RestClientException quotes the URL, key included.
            throw new GoongUnavailable(noAnswer.getClass().getSimpleName());
        }
        try {
            JsonNode body = text == null ? null : json.readTree(text);
            if (body == null || !body.isObject()) {
                throw new GoongUnavailable("answer is not a JSON object");
            }
            return body;
        } catch (IOException notJson) {
            throw new GoongUnavailable("answer is not JSON");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asText().strip();
        return value.isEmpty() ? null : value;
    }
}
