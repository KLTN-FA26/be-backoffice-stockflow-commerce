package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.http.HttpClientProperties;
import com.stockflow.common.http.RestClientFactory;
import com.stockflow.common.security.SecretCipher;
import com.stockflow.common.security.SecretCipherProperties;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notContaining;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;

/**
 * Ahamove's price estimate (kltn-docs 09 BR-30; POST /v3/orders/estimates,
 * https://developers.ahamove.com/docs/api-reference/order-apis/estimate-order-fee) - the real gateway and its real HTTP
 * client against a WireMock server standing in for partner-apistg.ahamove.com: several codes priced in one call, a
 * code the answer refuses or leaves out, every documented error, a 401 that renews the token, a reply slower than the
 * estimate waits, and the single-code retry of {@link CarrierEstimates} when the whole call is refused.
 *
 * <p>The answer's shape is the documented example; whether Ahamove refuses one code inside the array or fails the
 * whole call is not documented, so both are covered. Units of {@code distance} / {@code duration} are passed on as
 * answered.</p>
 */
class AhamoveEstimateWireMockTest {

    private static final String API_KEY = "aha-key-0123456789";
    private static final String ACCOUNT = "84908000000";
    private static final String PLANNED = "HAN-TRUCK-1000";
    private static final String OTHER = "HAN-TRUCK-2000";
    private static final WireMockServer AHAMOVE = new WireMockServer(options().dynamicPort());
    private static final List<CarrierBookingGateway.Stop> ROUTE = List.of(
            new CarrierBookingGateway.Stop("Lô CN3, KCN Quang Minh, Mê Linh, Hà Nội", "Kho HN", "0909000111", null),
            new CarrierBookingGateway.Stop("36 Trần Duy Hưng, Yên Hòa, Hà Nội", "Lan", "0912345678", "SO-1-S1"));
    /** The same route with the pickup's Goong point (09 BR-29): the drop-off has none. */
    private static final List<CarrierBookingGateway.Stop> ROUTE_WITH_POINT = List.of(
            new CarrierBookingGateway.Stop("Lô CN3, KCN Quang Minh, Mê Linh, Hà Nội", "Kho HN", "0909000111", null,
                    new GeoPoint(new BigDecimal("21.180561"), new BigDecimal("105.762390"), GeoPoint.Source.GOONG)),
            ROUTE.get(1));
    private static final Instant PICKUP = Instant.parse("2026-12-20T02:00:00Z");

    private final SecretCipher cipher = new SecretCipher(new SecretCipherProperties(
            Base64.getEncoder().encodeToString(new byte[32])));
    private final CarrierApiCalls calls = mock(CarrierApiCalls.class);
    private CarrierJpaEntity carrier;
    private AhamoveGateway gateway;
    private CarrierBookingGateway.Caller caller;

    @BeforeAll
    static void startAhamove() {
        AHAMOVE.start();
    }

    @AfterAll
    static void stopAhamove() {
        AHAMOVE.stop();
    }

    @BeforeEach
    void anApiCarrier() {
        AHAMOVE.resetAll();
        carrier = new CarrierJpaEntity(UUID.randomUUID(), "AHA");
        carrier.apply("AHA", "Ahamove", null, null, "ACTIVE");
        carrier.connect("API_BOOKING", true, null, "apikey",
                cipher.seal("webhook-credential-0123456789", CarrierService.context(carrier, "webhook-auth-value")),
                null, "STAGING", ACCOUNT, cipher.seal(API_KEY, CarrierService.context(carrier, "api-key")), Map.of());
        AhamoveProperties properties = new AhamoveProperties(AHAMOVE.baseUrl(), AHAMOVE.baseUrl(),
                "Khách hàng muốn hủy đơn", null);
        gateway = new AhamoveGateway(new RestClientFactory(new HttpClientProperties(Duration.ofSeconds(2),
                Duration.ofSeconds(10))), properties, calls, new ObjectMapper());
        caller = new CarrierSecrets(cipher).caller(carrier, null);
        AHAMOVE.stubFor(post(urlEqualTo("/v3/accounts/token"))
                .willReturn(okJson("{\"token\":\"t1\",\"refresh_token\":\"r\"}")));
    }

    private static String priced(String code, long total, double distance) {
        return "{\"service_id\":\"" + code + "\",\"data\":{\"distance\":" + distance + ",\"duration\":954,"
                + "\"distance_fee\":" + total + ",\"request_fee\":0,\"stop_fee\":0,\"vat_fee\":0,\"discount\":0,"
                + "\"total_fee\":" + total + ",\"total_price\":" + total + "}}";
    }

    private List<CarrierBookingGateway.ServiceEstimate> estimate(List<String> codes) {
        return gateway.estimate(caller, new CarrierBookingGateway.EstimateRequest(PICKUP, ROUTE, codes));
    }

    @Test
    @DisplayName("several codes in one call: the points as booking writes them, services [{_id, requests: []}], "
            + "BALANCE; one price per code, in the order asked")
    void pricesSeveralCodes() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).willReturn(okJson("["
                + priced(OTHER, 715_000, 13.47) + "," + priced(PLANNED, 515_000, 13.47) + "]")));

        List<CarrierBookingGateway.ServiceEstimate> found = estimate(List.of(PLANNED, OTHER));

        assertThat(found).extracting(CarrierBookingGateway.ServiceEstimate::serviceCode).containsExactly(PLANNED, OTHER);
        assertThat(found.get(0).totalPrice()).isEqualByComparingTo("515000");
        assertThat(found.get(0).distance()).isEqualByComparingTo(new BigDecimal("13.47"));
        assertThat(found.get(0).duration()).isEqualByComparingTo("954");
        assertThat(found.get(1).totalPrice()).isEqualByComparingTo("715000");
        AHAMOVE.verify(postRequestedFor(urlEqualTo("/v3/orders/estimates"))
                .withHeader("Authorization", equalTo("Bearer t1"))
                .withRequestBody(matchingJsonPath("$.order_time", equalTo(String.valueOf(PICKUP.getEpochSecond()))))
                .withRequestBody(matchingJsonPath("$.payment_method", equalTo("BALANCE")))
                .withRequestBody(matchingJsonPath("$.services", equalToJson("[{\"_id\":\"" + PLANNED
                        + "\",\"requests\":[]},{\"_id\":\"" + OTHER + "\",\"requests\":[]}]")))
                .withRequestBody(matchingJsonPath("$.path[0].address", equalTo(ROUTE.get(0).address())))
                .withRequestBody(matchingJsonPath("$.path[1].tracking_number", equalTo("SO-1-S1")))
                .withRequestBody(matchingJsonPath("$.path[1].mobile", equalTo("0912345678"))));
    }

    @Test
    @DisplayName("09 BR-29: a point with coordinates is priced with its lat/lng, as booking sends them; one without "
            + "is priced by its address alone")
    void pricesWithTheCoordinates() throws Exception {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates"))
                .willReturn(okJson("[" + priced(PLANNED, 515_000, 13.47) + "]")));

        gateway.estimate(caller, new CarrierBookingGateway.EstimateRequest(PICKUP, ROUTE_WITH_POINT, List.of(PLANNED)));

        JsonNode path = new ObjectMapper().readTree(AHAMOVE.findAll(postRequestedFor(urlEqualTo("/v3/orders/estimates")))
                .get(0).getBodyAsString()).path("path");
        assertThat(path.get(0).path("lat").decimalValue()).isEqualByComparingTo("21.180561");
        assertThat(path.get(0).path("lng").decimalValue()).isEqualByComparingTo("105.762390");
        assertThat(path.get(1).path("address").asText()).isEqualTo(ROUTE.get(1).address());
        assertThat(path.get(1).has("lat")).isFalse();
        assertThat(path.get(1).has("lng")).isFalse();
    }

    @Test
    @DisplayName("an entry without data is that code's refusal; a code missing from the answer is not priced")
    void refusalInsideTheArray() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).willReturn(okJson("[" + priced(PLANNED, 515_000, 9)
                + ",{\"service_id\":\"" + OTHER + "\",\"code\":\"INVALID_PICKUP_AREA\",\"title\":\"Out of area\"}]")));

        List<CarrierBookingGateway.ServiceEstimate> found = estimate(List.of(PLANNED, OTHER, "HAN-TRUCK-500"));

        assertThat(found.get(0).priced()).isTrue();
        assertThat(found.get(1).priced()).isFalse();
        assertThat(found.get(1).refusalCode()).isEqualTo("INVALID_PICKUP_AREA");
        assertThat(found.get(1).refusalReason()).isEqualTo("Out of area");
        assertThat(found.get(2).priced()).isFalse();
        assertThat(found.get(2).refusalCode()).isNull();
    }

    @ParameterizedTest(name = "{0} {1} refuses the whole call with its code")
    @CsvSource({"400,BAD_REQUEST", "400,MISSING_REQUIRED_INFO", "400,MISSING_PATH_INFO", "400,INVALID_LOCATION",
            "404,SERVICE_NOT_FOUND", "404,REQUEST_NOT_FOUND", "406,INVALID_MAX_DISTANCE", "406,INVALID_MAX_STOP_POINT",
            "406,INVALID_MIN_STOP_POINT", "406,SERVICE_NOT_VALID_AT_PICKUP", "406,INVALID_PICKUP_AREA",
            "406,INVALID_DELIVERY_AREA", "406,INVALID_FUTURE_ORDER_TIME"})
    void documentedRefusals(int status, String code) {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody("{\"code\":\"" + code
                        + "\",\"title\":\"refused\"}")));

        CarrierBookingGateway.CarrierCallFailed failed = catchThrowableOfType(
                CarrierBookingGateway.CarrierCallFailed.class, () -> estimate(List.of(PLANNED)));

        assertThat(failed.answered()).isTrue();
        assertThat(failed.code()).isEqualTo(code);
        assertThat(CarrierRefusals.keyOf(code)).isEqualTo("carrier.refusal." + code);
    }

    @ParameterizedTest(name = "{0} is no answer to rely on")
    @CsvSource({"500,'{\"title\":\"không thể định vị khu vực tỉnh thành của địa chỉ\"}'",
            "503,'{\"code\":\"SERVICE_UNAVAILABLE\"}'"})
    void serverErrorsAreNoAnswer(int status, String body) {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));

        CarrierBookingGateway.CarrierCallFailed failed = catchThrowableOfType(
                CarrierBookingGateway.CarrierCallFailed.class, () -> estimate(List.of(PLANNED)));

        assertThat(failed.answered()).isFalse();
    }

    @Test
    @DisplayName("a 401 asks for a new token once and asks the estimate again")
    void renewsAStaleToken() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/accounts/token")).inScenario("token")
                .whenScenarioStateIs(Scenario.STARTED).willReturn(okJson("{\"token\":\"old\"}"))
                .willSetStateTo("renewed"));
        AHAMOVE.stubFor(post(urlEqualTo("/v3/accounts/token")).inScenario("token")
                .whenScenarioStateIs("renewed").willReturn(okJson("{\"token\":\"new\"}")));
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).withHeader("Authorization", equalTo("Bearer old"))
                .willReturn(aResponse().withStatus(401).withBody("{\"code\":\"NOT_AUTHORIZED\"}")));
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).withHeader("Authorization", equalTo("Bearer new"))
                .willReturn(okJson("[" + priced(PLANNED, 515_000, 9) + "]")));

        assertThat(estimate(List.of(PLANNED)).get(0).totalPrice()).isEqualByComparingTo("515000");
    }

    @Test
    @DisplayName("slower than the estimate's 5 s: no answer, not a refusal")
    void slowIsNoAnswer() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates"))
                .willReturn(okJson("[" + priced(PLANNED, 515_000, 9) + "]").withFixedDelay(6_500)));

        long started = System.nanoTime();
        CarrierBookingGateway.CarrierCallFailed failed = catchThrowableOfType(
                CarrierBookingGateway.CarrierCallFailed.class, () -> estimate(List.of(PLANNED)));

        assertThat(failed.answered()).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(6_400));
    }

    @Test
    @DisplayName("CarrierEstimates: the whole call refused for every code -> the planned code asked alone; the others "
            + "carry the call's refusal")
    void singleCodeRetry() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).withRequestBody(containing(OTHER))
                .willReturn(aResponse().withStatus(406).withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"SERVICE_NOT_VALID_AT_PICKUP\"}")));
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).withRequestBody(notContaining(OTHER))
                .willReturn(okJson("[" + priced(PLANNED, 515_000, 9) + "]")));

        CarrierEstimates.Result result = estimates().estimate(carrier, ROUTE, List.of(PLANNED, OTHER), PICKUP, PLANNED);

        assertThat(result.available()).isTrue();
        assertThat(result.callFailed().code()).isEqualTo("SERVICE_NOT_VALID_AT_PICKUP");
        assertThat(result.estimates().get(0).totalPrice()).isEqualByComparingTo("515000");
        assertThat(result.estimates().get(1).priced()).isFalse();
        assertThat(result.estimates().get(1).refusalCode()).isEqualTo("SERVICE_NOT_VALID_AT_PICKUP");
        AHAMOVE.verify(2, postRequestedFor(urlEqualTo("/v3/orders/estimates")));
    }

    @Test
    @DisplayName("CarrierEstimates: no answer is not retried (the dispatcher would wait twice)")
    void noAnswerIsNotRetried() {
        AHAMOVE.stubFor(post(urlEqualTo("/v3/orders/estimates")).willReturn(aResponse().withStatus(503)));

        CarrierEstimates.Result result = estimates().estimate(carrier, ROUTE, List.of(PLANNED, OTHER), PICKUP, PLANNED);

        assertThat(result.available()).isFalse();
        assertThat(result.callFailed().answered()).isFalse();
        AHAMOVE.verify(1, postRequestedFor(urlEqualTo("/v3/orders/estimates")));
    }

    /** The service without its cache proxy: every call reaches WireMock. */
    private CarrierEstimates estimates() {
        return new CarrierEstimates(new CarrierEstimateCalls(gateway), new CarrierSecrets(cipher),
                Clock.fixed(Instant.parse("2026-12-01T03:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("the cache key: same points, codes and 5-minute bucket share an entry; another time does not; no key")
    void cacheKey() {
        CarrierBookingGateway.EstimateRequest at = new CarrierBookingGateway.EstimateRequest(PICKUP, ROUTE,
                List.of(PLANNED));
        CarrierBookingGateway.EstimateRequest twoMinutesLater = new CarrierBookingGateway.EstimateRequest(
                PICKUP.plusSeconds(120), ROUTE, List.of(PLANNED));
        CarrierBookingGateway.EstimateRequest anHourLater = new CarrierBookingGateway.EstimateRequest(
                PICKUP.plusSeconds(3600), ROUTE, List.of(PLANNED));
        Instant now = Instant.parse("2026-12-01T03:00:00Z");

        String key = CarrierEstimates.keyOf(carrier, caller, at, now);
        assertThat(CarrierEstimates.keyOf(carrier, caller, twoMinutesLater, now)).isEqualTo(key);
        assertThat(CarrierEstimates.keyOf(carrier, caller, anHourLater, now)).isNotEqualTo(key);
        assertThat(key).doesNotContain(API_KEY);
        // A point picked since (09 BR-29) is a different request: priced again, not read from the text's entry.
        assertThat(CarrierEstimates.keyOf(carrier, caller, new CarrierBookingGateway.EstimateRequest(PICKUP,
                ROUTE_WITH_POINT, List.of(PLANNED)), now)).isNotEqualTo(key);
    }
}
