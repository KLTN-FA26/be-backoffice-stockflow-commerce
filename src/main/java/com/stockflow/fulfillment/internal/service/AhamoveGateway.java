package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.common.http.RestClientFactory;
import com.stockflow.fulfillment.internal.domain.CarrierApiEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ahamove's partner API v3 (3-4; developers.ahamove.com): {@code POST /v3/accounts/token},
 * {@code GET /v3/services?city_id=&delivery_type=TRUCK}, {@code POST /v3/orders}, {@code DELETE /v3/orders/{id}},
 * {@code GET /v3/orders/{id}} (the order as it is now: after a refused cancel, and before a final outcome its unsigned
 * callback reported is applied).
 *
 * <p>A token is asked for with the carrier's account (the registered phone number) and key, and kept in memory for that
 * account and key: on production it lasts a year, and asking for a new one invalidates the old (Ahamove's FAQ), so it is
 * asked for only when there is none or a call answers 401 - then once more, and the call retried once. The deployment
 * runs one instance; with several, each would invalidate the others' token and recover on the next 401.</p>
 *
 * <p>The order is placed as Ahamove expects: the pickup first and each drop-off after it in the dispatcher's order, our
 * shipment code as each drop-off's {@code tracking_number} (echoed in Ahamove's events, by which 3-5 finds the
 * shipment), the internal load code in {@code remarks} (09 §4.1 step 3), {@code payment_method BALANCE} - the business
 * pays, nothing is collected - and no special requests. A point the user placed on the map (a Goong suggestion they
 * picked, kltn-docs 18 BR-13) carries {@code lat} and {@code lng} as numbers next to its {@code address}, as Ahamove
 * recommends (09 BR-29): on 30/11/2026 Ahamove refused a booking (400 INVALID_LOCATION) because it could not place an
 * address text on the map. A point without one is sent as before, the address alone, and Ahamove places it itself.</p>
 */
@Component
@ConditionalOnProperty(prefix = "stockflow.fulfillment.ahamove", name = "mode", havingValue = "live",
        matchIfMissing = true)
class AhamoveGateway implements CarrierBookingGateway {

    static final String SERVICE = "ahamove";
    private static final Logger log = LoggerFactory.getLogger(AhamoveGateway.class);

    /**
     * The estimate's own read timeout (09 BR-30): a dispatcher waits for the price table while choosing a time, and a
     * price that comes too late is worth less than "not available now". Booking keeps the shared timeout - an order that
     * may have been created is waited for.
     */
    static final Duration ESTIMATE_READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration ESTIMATE_CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private final RestClient staging;
    private final RestClient production;
    private final RestClient estimateStaging;
    private final RestClient estimateProduction;
    private final AhamoveProperties properties;
    private final CarrierApiCalls calls;
    private final ObjectMapper json;
    private final Map<String, String> tokens = new ConcurrentHashMap<>();

    AhamoveGateway(RestClientFactory clients, AhamoveProperties properties, CarrierApiCalls calls, ObjectMapper json) {
        this.staging = clients.forService(SERVICE, properties.stagingUrl()).build();
        this.production = clients.forService(SERVICE, properties.productionUrl()).build();
        this.estimateStaging = clients.forService(SERVICE, properties.stagingUrl())
                .requestFactory(estimateRequests()).build();
        this.estimateProduction = clients.forService(SERVICE, properties.productionUrl())
                .requestFactory(estimateRequests()).build();
        this.properties = properties;
        this.calls = calls;
        this.json = json;
    }

    @Override
    public Placed place(Caller caller, Order order) {
        ObjectNode body = json.createObjectNode();
        body.put("order_time", order.pickupAt() == null ? 0 : order.pickupAt().getEpochSecond());
        ArrayNode path = body.putArray("path");
        for (Stop stop : order.route()) {
            putPoint(path, stop);
        }
        body.put("service_id", order.serviceCode());
        body.putArray("requests");
        body.put("payment_method", "BALANCE");
        putIfPresent(body, "remarks", order.remarks());
        Answer answer = authorised(caller, "BOOK", HttpMethod.POST, "/v3/orders", body.toString());
        JsonNode placed = answer.json();
        String orderId = text(placed, "order_id");
        if (orderId == null && placed != null && placed.has("order")) {
            orderId = text(placed.get("order"), "_id");
        }
        if (orderId == null) {
            throw new CarrierCallFailed(true, null, "Ahamove answered without an order id");
        }
        return new Placed(orderId, text(placed, "shared_link"));
    }

    /**
     * {@code POST /v3/orders/estimates} (https://developers.ahamove.com/docs/api-reference/order-apis/estimate-order-fee;
     * 09 BR-30): the points written exactly as {@link #place} writes them, every code in one call as
     * {@code services: [{_id, requests: []}]} (no add-ons, as booking sends none), the same payment method. The answer is
     * an array, one entry per service: {@code {service_id, data: {distance, duration, distance_fee, request_fee, stop_fee,
     * vat_fee, discount, total_fee, total_price}}}. The docs give no unit for {@code distance} or {@code duration} - they
     * are passed on as answered - and do not say whether one service the carrier refuses comes back inside the array or
     * fails the call: an entry without {@code data} is read as that code's refusal (its {@code code} / {@code error} and
     * words), and a code missing from the answer as not priced; a refused call is the caller's to retry
     * ({@link CarrierEstimates}).
     */
    @Override
    public List<ServiceEstimate> estimate(Caller caller, EstimateRequest request) {
        ObjectNode body = json.createObjectNode();
        body.put("order_time", request.orderTime() == null ? 0 : request.orderTime().getEpochSecond());
        ArrayNode path = body.putArray("path");
        for (Stop stop : request.route()) {
            putPoint(path, stop);
        }
        ArrayNode services = body.putArray("services");
        for (String code : request.serviceCodes()) {
            ObjectNode service = services.addObject();
            service.put("_id", code);
            service.putArray("requests");
        }
        body.put("payment_method", "BALANCE");
        Answer answer = authorised(caller, "ESTIMATE", HttpMethod.POST, "/v3/orders/estimates", body.toString());
        if (answer.json() == null || !answer.json().isArray()) {
            throw new CarrierCallFailed(true, null, "Ahamove answered the estimate with nothing that reads as prices");
        }
        Map<String, ServiceEstimate> found = new java.util.LinkedHashMap<>();
        for (JsonNode entry : answer.json()) {
            String code = text(entry, "service_id");
            if (code != null) {
                found.putIfAbsent(code, estimateOf(code, entry));
            }
        }
        List<ServiceEstimate> estimates = new ArrayList<>();
        for (String code : request.serviceCodes()) {
            estimates.add(found.getOrDefault(code, ServiceEstimate.refused(code, null,
                    "Ahamove gave no price for this service")));
        }
        return estimates;
    }

    private static ServiceEstimate estimateOf(String code, JsonNode entry) {
        JsonNode data = entry.get("data");
        if (data != null && data.isObject() && data.path("total_price").isNumber()) {
            return new ServiceEstimate(code, decimal(data, "total_price"), decimal(data, "distance_fee"),
                    decimal(data, "request_fee"), decimal(data, "stop_fee"), decimal(data, "vat_fee"),
                    decimal(data, "discount"), decimal(data, "distance"), decimal(data, "duration"), null, null);
        }
        JsonNode why = data != null && data.isObject() ? data : entry;
        return ServiceEstimate.refused(code, firstNonNull(text(why, "code"), text(why, "error")),
                firstNonNull(text(why, "title"), text(why, "message"), text(why, "description"),
                        "Ahamove gave no price for this service"));
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.decimalValue() : null;
    }

    /** One point of a route, written the same way for an order and for an estimate. */
    private static void putPoint(ArrayNode path, Stop stop) {
        ObjectNode point = path.addObject();
        point.put("address", stop.address());
        // The point of the Goong suggestion picked for the address, when there is one (09 BR-29, 18 BR-13).
        if (stop.geo() != null) {
            point.put("lat", stop.geo().latitude());
            point.put("lng", stop.geo().longitude());
        }
        putIfPresent(point, "name", stop.name());
        putIfPresent(point, "mobile", stop.phone());
        putIfPresent(point, "tracking_number", stop.trackingNumber());
    }

    private static JdkClientHttpRequestFactory estimateRequests() {
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(ESTIMATE_CONNECT_TIMEOUT).build());
        requests.setReadTimeout(ESTIMATE_READ_TIMEOUT);
        return requests;
    }

    @Override
    public void cancel(Caller caller, String orderId) {
        ObjectNode body = json.createObjectNode();
        body.put("comment", properties.cancelComment());
        authorised(caller, "CANCEL", HttpMethod.DELETE, "/v3/orders/" + UriUtils.encodePathSegment(orderId,
                StandardCharsets.UTF_8), body.toString());
    }

    @Override
    public java.util.Optional<OrderState> orderState(Caller caller, String orderId) {
        Answer answer;
        try {
            answer = authorised(caller, "STATUS", HttpMethod.GET, "/v3/orders/" + UriUtils.encodePathSegment(orderId,
                    StandardCharsets.UTF_8), null);
        } catch (CarrierCallFailed failed) {
            if (failed.answered() && failed.getMessage() != null && failed.getMessage().startsWith("404")) {
                return java.util.Optional.empty();
            }
            if (failed.answered() && passing(failed.getMessage())) {
                // Too many requests, too early, timed out: Ahamove said nothing about the order - asked again later it
                // will. Told apart from a refusal, which is a verdict.
                throw new CarrierCallFailed(false, failed.code(), failed.getMessage());
            }
            throw failed;
        }
        JsonNode order = answer.json();
        if (order != null && order.has("order") && order.get("order").isObject()) {
            order = order.get("order");
        }
        if (order == null || !order.isObject()) {
            // A 200 with no order in it is not "no such order" (that is a 404): nothing was learnt.
            throw new CarrierCallFailed(false, null, "Ahamove answered the lookup of order " + orderId
                    + " with nothing that reads as an order");
        }
        // The order as its callbacks carry it: path[0] is the pickup, each point after it a drop-off.
        List<String> stops = new ArrayList<>();
        JsonNode path = order.get("path");
        if (path != null && path.isArray()) {
            for (int k = 1; k < path.size(); k++) {
                String status = upper(text(path.get(k), "status"));
                stops.add(status == null ? "" : status);
            }
        }
        return java.util.Optional.of(new OrderState(upper(text(order, "status")), upper(text(order, "sub_status")),
                stops));
    }

    /** 408, 425, 429: the request was not served this time; the same one may be later. */
    private static boolean passing(String described) {
        return described != null
                && (described.startsWith("408") || described.startsWith("425") || described.startsWith("429"));
    }

    private static String upper(String value) {
        return value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    @Override
    public List<ServiceOption> services(Caller caller, String cityId) {
        Answer answer = authorised(caller, "SERVICES", HttpMethod.GET, "/v3/services?city_id="
                + UriUtils.encodeQueryParam(cityId, StandardCharsets.UTF_8) + "&delivery_type=TRUCK", null);
        List<ServiceOption> options = new ArrayList<>();
        if (answer.json() != null && answer.json().isArray()) {
            for (JsonNode service : answer.json()) {
                String id = text(service, "_id");
                if (id != null) {
                    String name = text(service, "name_vi_vn");
                    options.add(new ServiceOption(id, name != null ? name : firstNonNull(text(service, "name"),
                            text(service, "description_vi_vn"), id), text(service, "city_id")));
                }
            }
        }
        return options;
    }

    // ------------------------------------------------------------------ the calls

    private record Answer(int status, String body, JsonNode json) { }

    /** A call with the carrier's token; on 401 a new token is asked for and the call made once more. */
    private Answer authorised(Caller caller, String operation, HttpMethod method, String path, String body) {
        String key = tokenKey(caller);
        String token = tokenFor(key, caller);
        Answer answer = call(caller, operation, method, path, body, token);
        if (answer.status() == 401) {
            tokens.remove(key, token);
            token = tokenFor(key, caller);
            answer = call(caller, operation, method, path, body, token);
        }
        if (answer.status() >= 400) {
            throw refusal(answer);
        }
        return answer;
    }

    /** The kept token, or a new one asked for (not inside the map's compute: the call can take seconds). */
    private String tokenFor(String key, Caller caller) {
        String kept = tokens.get(key);
        if (kept != null) {
            return kept;
        }
        String fresh = token(caller);
        tokens.put(key, fresh);
        return fresh;
    }

    private String token(Caller caller) {
        ObjectNode body = json.createObjectNode();
        body.put("mobile", caller.account());
        body.put("api_key", caller.apiKey());
        Answer answer = call(caller, "TOKEN", HttpMethod.POST, "/v3/accounts/token", body.toString(), null);
        if (answer.status() >= 400) {
            throw refusal(answer);
        }
        String token = text(answer.json(), "token");
        if (token == null) {
            throw new CarrierCallFailed(true, null, "Ahamove answered the token request without a token");
        }
        return token;
    }

    private Answer call(Caller caller, String operation, HttpMethod method, String path, String body, String token) {
        boolean live = caller.environment() == CarrierApiEnvironment.PRODUCTION;
        RestClient client = "ESTIMATE".equals(operation) ? (live ? estimateProduction : estimateStaging)
                : (live ? production : staging);
        long started = System.nanoTime();
        try {
            RestClient.RequestBodySpec request = client.method(method).uri(path)
                    .accept(MediaType.APPLICATION_JSON);
            if (token != null) {
                request = request.header("Authorization", "Bearer " + token);
            }
            if (body != null) {
                request = request.contentType(MediaType.APPLICATION_JSON).body(body);
            }
            Answer answer = request.exchange((req, res) -> {
                byte[] bytes = res.getBody().readAllBytes();
                String text = new String(bytes, StandardCharsets.UTF_8);
                return new Answer(res.getStatusCode().value(), text, parse(text));
            });
            long millis = (System.nanoTime() - started) / 1_000_000;
            boolean ok = answer.status() < 400;
            // A token call carries the key and answers with the token: neither goes to the log.
            boolean secret = "TOKEN".equals(operation);
            logCall(caller, operation, ok ? CarrierApiCalls.Outcome.OK : CarrierApiCalls.Outcome.REFUSED,
                    answer.status(), secret ? null : body, secret ? null : answer.body(), ok ? null : describe(answer),
                    millis);
            return answer;
        } catch (RestClientException noAnswer) {
            long millis = (System.nanoTime() - started) / 1_000_000;
            logCall(caller, operation, CarrierApiCalls.Outcome.NO_ANSWER, null, "TOKEN".equals(operation) ? null : body,
                    null, noAnswer.getClass().getSimpleName(), millis);
            log.warn("Ahamove {} for carrier {} got no answer: {}", operation, caller.carrierId(),
                    noAnswer.getClass().getSimpleName());
            throw new CarrierCallFailed(false, null, "Ahamove did not answer");
        }
    }

    /**
     * Writes the call to the log, and nothing it does fails the call: an order Ahamove created must reach the booking
     * even if its log line could not be written (a full pool, a constraint).
     */
    private void logCall(Caller caller, String operation, CarrierApiCalls.Outcome outcome, Integer status,
                         String request, String response, String error, long millis) {
        try {
            calls.record(caller.carrierId(), caller.bookingId(), operation, outcome, status, request, response, error,
                    millis);
        } catch (RuntimeException unlogged) {
            log.warn("Ahamove {} for carrier {} could not be logged: {}", operation, caller.carrierId(),
                    unlogged.getClass().getSimpleName());
        }
    }

    /**
     * A 4xx is Ahamove refusing; a 5xx is not an answer to rely on - a gateway's error page, or Ahamove failing after it
     * may have acted - so it counts as no answer.
     */
    private CarrierCallFailed refusal(Answer answer) {
        String code = answer.json() == null ? null : firstNonNull(text(answer.json(), "code"),
                text(answer.json(), "error"));
        return new CarrierCallFailed(answer.status() < 500, code, describe(answer));
    }

    /** "406 SERVICE_NOT_VALID_AT_PICKUP: <Ahamove's words>", from whatever the error body carries. */
    private static String describe(Answer answer) {
        JsonNode body = answer.json();
        String code = body == null ? null : firstNonNull(text(body, "code"), text(body, "error"));
        String words = body == null ? null : firstNonNull(text(body, "title"), text(body, "message"),
                text(body, "description"), text(body, "detail"));
        if (code == null && words == null) {
            words = answer.body() == null || answer.body().isBlank() ? null
                    : answer.body().length() <= 200 ? answer.body() : answer.body().substring(0, 200) + "...";
        }
        StringBuilder out = new StringBuilder().append(answer.status());
        if (code != null) {
            out.append(' ').append(code);
        }
        if (words != null) {
            out.append(": ").append(words);
        }
        return out.toString();
    }

    private JsonNode parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return json.readTree(text);
        } catch (IOException notJson) {
            return null;
        }
    }

    /** The token's cache key: the carrier, its environment, account and key - a new key asks for a new token. */
    private static String tokenKey(Caller caller) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(caller.apiKey().getBytes(StandardCharsets.UTF_8));
            return caller.carrierId() + "|" + caller.environment() + "|" + caller.account() + "|"
                    + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null && !value.isBlank()) {
            node.put(field, value);
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asText();
        return value.isBlank() ? null : value;
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }
}
