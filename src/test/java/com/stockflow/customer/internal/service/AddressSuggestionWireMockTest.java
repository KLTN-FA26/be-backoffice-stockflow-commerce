package com.stockflow.customer.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.stockflow.common.http.HttpClientProperties;
import com.stockflow.common.http.RestClientFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Address suggestions (kltn-docs 18 BR-13) - the real Goong client and its real HTTP client against a WireMock server
 * standing in for rsapi.goong.io. Whatever Goong does, the person gets suggestions or nothing, never an error.
 *
 * <p>AutoComplete's answer is the shape checked with a real key on 01/12/2026. Place Detail's answer is modelled on
 * Goong's geocode answer ({@code formatted_address}, {@code geometry.location}) plus {@code compound}: it has not been
 * checked against Goong (docs.goong.io was out of reach) - see {@link GoongClient}.</p>
 */
class AddressSuggestionWireMockTest {

    private static final String KEY = "goong-test-key";
    private static final WireMockServer GOONG = new WireMockServer(options().dynamicPort());

    private AddressSuggestionService service;

    @BeforeAll
    static void startGoong() {
        GOONG.start();
    }

    @AfterAll
    static void stopGoong() {
        GOONG.stop();
    }

    @BeforeEach
    void aServiceOnGoong() {
        GOONG.resetAll();
        service = serviceWithKey(KEY);
    }

    private static AddressSuggestionService serviceWithKey(String key) {
        GoongProperties properties = new GoongProperties(key, GOONG.baseUrl(), Duration.ofMillis(400), "truck");
        HttpClientProperties http = new HttpClientProperties(Duration.ofSeconds(1), Duration.ofSeconds(10));
        return new AddressSuggestionService(new GoongClient(new RestClientFactory(http), http, properties,
                new ObjectMapper()), properties);
    }

    @Test
    @DisplayName("OK: Goong's predictions, at most five, asked with the key, the text as typed (spaces tidied), limit 5")
    void suggestsAddresses() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete")).willReturn(okJson("""
                {"status":"OK","predictions":[
                  {"description":"36 Đường Trần Duy Hưng, Yên Hòa, Hà Nội","place_id":"p1/a=="},
                  {"description":"KCN Quang Minh, Mê Linh, Hà Nội","place_id":"p2"},
                  {"description":"no id"},
                  {"description":"3","place_id":"p3"},{"description":"4","place_id":"p4"},
                  {"description":"5","place_id":"p5"},{"description":"6","place_id":"p6"}]}""")));

        var found = service.suggest("  36 Trần Duy Hưng,   Yên Hòa ");

        assertThat(found).hasSize(5).first()
                .isEqualTo(new AddressSuggestion("p1/a==", "36 Đường Trần Duy Hưng, Yên Hòa, Hà Nội"));
        GOONG.verify(getRequestedFor(urlPathEqualTo("/Place/AutoComplete"))
                .withQueryParam("api_key", equalTo(KEY))
                .withQueryParam("input", equalTo("36 Trần Duy Hưng, Yên Hòa"))
                .withQueryParam("limit", equalTo("5")));
    }

    @Test
    @DisplayName("ZERO_RESULTS: no suggestion")
    void nothingFound() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete"))
                .willReturn(okJson("{\"status\":\"ZERO_RESULTS\",\"predictions\":[]}")));

        assertThat(service.suggest("Lô CN3 KCN Quang Minh")).isEmpty();
    }

    @Test
    @DisplayName("an error status (a refused key), a 500, a body that is not JSON: no suggestion, no exception")
    void goongErrorsAreNoSuggestion() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete"))
                .willReturn(okJson("{\"status\":\"REQUEST_DENIED\",\"error_message\":\"bad key\"}")));
        assertThat(service.suggest("KCN Quang Minh")).isEmpty();

        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete")).willReturn(aResponse().withStatus(500)));
        assertThat(service.suggest("KCN Quang Minh")).isEmpty();

        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete"))
                .willReturn(aResponse().withStatus(200).withBody("<html>gateway</html>")));
        assertThat(service.suggest("KCN Quang Minh")).isEmpty();
    }

    @Test
    @DisplayName("Goong slower than the read timeout: no suggestion, the person keeps typing")
    void slowGoongIsNoSuggestion() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete"))
                .willReturn(okJson("{\"status\":\"OK\",\"predictions\":[]}").withFixedDelay(1500)));

        long started = System.nanoTime();
        assertThat(service.suggest("KCN Quang Minh")).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1400));
    }

    @Test
    @DisplayName("fewer than 3 characters, or no key configured: Goong is not asked at all")
    void notAskedBelowThreeCharactersOrWithoutAKey() {
        assertThat(service.suggest("KC ")).isEmpty();
        assertThat(service.suggest(null)).isEmpty();
        assertThat(serviceWithKey("").suggest("KCN Quang Minh")).isEmpty();
        assertThat(serviceWithKey("").place("p1")).isEmpty();

        assertThat(GOONG.getAllServeEvents()).isEmpty();
    }

    @Test
    @DisplayName("Place Detail: the picked place's address, point and Goong's province and ward names")
    void detailOfAPickedSuggestion() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail")).withQueryParam("place_id", equalTo("p1/a=="))
                .willReturn(okJson("""
                        {"status":"OK","result":{"place_id":"p1/a==",
                          "formatted_address":"KCN Quang Minh, Mê Linh, Hà Nội",
                          "geometry":{"location":{"lat":21.180561,"lng":105.76239}},
                          "compound":{"commune":"Quang Minh","province":"Hà Nội"}}}""")));

        var place = service.place("p1/a==").orElseThrow();

        assertThat(place.formattedAddress()).isEqualTo("KCN Quang Minh, Mê Linh, Hà Nội");
        assertThat(place.latitude()).isEqualByComparingTo(new BigDecimal("21.180561"));
        assertThat(place.longitude()).isEqualByComparingTo(new BigDecimal("105.76239"));
        assertThat(place.provinceName()).isEqualTo("Hà Nội");
        assertThat(place.wardName()).isEqualTo("Quang Minh");
        GOONG.verify(getRequestedFor(urlPathEqualTo("/Place/Detail")).withQueryParam("api_key", equalTo(KEY)));
    }

    @Test
    @DisplayName("Place Detail without a point, with an error, or timing out: no place (typed by hand)")
    void detailWithoutAPointIsNoPlace() {
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail")).withQueryParam("place_id", equalTo("nopoint"))
                .willReturn(okJson("{\"status\":\"OK\",\"result\":{\"formatted_address\":\"Hà Nội\"}}")));
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail")).withQueryParam("place_id", equalTo("broken"))
                .willReturn(aResponse().withStatus(503)));
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail")).withQueryParam("place_id", equalTo("slow"))
                .willReturn(okJson("{\"status\":\"OK\",\"result\":{}}").withFixedDelay(1500)));

        assertThat(service.place("nopoint")).isEmpty();
        assertThat(service.place("broken")).isEmpty();
        assertThat(service.place("slow")).isEmpty();
        assertThat(service.place(" ")).isEmpty();
    }

    @Test
    @DisplayName("the cache key is the tidied text in lower case: typing it twice differently is one entry")
    void tidyIsTheCacheKeyBasis() {
        assertThat(AddressSuggestionService.tidy("  KCN\tQuang   Minh ")).isEqualTo("KCN Quang Minh");
        // NFC: "ò" as o + combining grave is the same letter as the precomposed one.
        assertThat(AddressSuggestionService.tidy("Hòa")).isEqualTo("Hòa");
        assertThat(AddressSuggestionService.tidy("   ")).isNull();
    }
}
