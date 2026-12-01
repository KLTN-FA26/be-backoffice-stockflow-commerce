package com.stockflow.customer.internal.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.stockflow.common.cache.CacheNames;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The address suggestion caches through the real Redis cache (kltn-docs 18 BR-13): the same text, or the same picked
 * place, asked twice reaches Goong once, and the second answer is the first one, read back as the same types.
 *
 * <p>This is what a test without the application cannot show: the cache's mapper writes a type id only for non-final
 * types, so a record or a {@code List.copyOf} list cached as such is read back as maps and every call misses (see
 * {@link GoongClient}). Each test asks a text of its own, so a cached context shared with another class cannot answer
 * it from before.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class GoongClientCacheIntegrationTest {

    private static final WireMockServer GOONG = startedGoong();

    @Autowired
    private AddressSuggestionService suggestions;

    @Autowired
    private CacheManager caches;

    private static WireMockServer startedGoong() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        return server;
    }

    @DynamicPropertySource
    static void goongOnWireMock(DynamicPropertyRegistry properties) {
        properties.add("stockflow.geo.goong.api-key", () -> "goong-test-key");
        properties.add("stockflow.geo.goong.base-url", GOONG::baseUrl);
    }

    @AfterAll
    static void stopGoong() {
        GOONG.stop();
    }

    @BeforeEach
    void freshGoong() {
        GOONG.resetAll();
    }

    @Test
    @DisplayName("The same text asked twice (in another case and spacing) reaches Goong once; the cached answer is the same suggestions")
    void suggestionsComeFromTheCacheTheSecondTime() {
        String street = "Trần Duy Hưng " + UUID.randomUUID();
        GOONG.stubFor(get(urlPathEqualTo("/Place/AutoComplete")).willReturn(okJson("""
                {"status":"OK","predictions":[
                  {"description":"36 Đường Trần Duy Hưng, Yên Hòa, Hà Nội","place_id":"p1"},
                  {"description":"KCN Quang Minh, Mê Linh, Hà Nội","place_id":"p2"}]}""")));

        var first = suggestions.suggest("36 " + street);
        var second = suggestions.suggest("  36   " + street.toUpperCase(Locale.ROOT) + " ");

        assertThat(first).containsExactly(
                new AddressSuggestion("p1", "36 Đường Trần Duy Hưng, Yên Hòa, Hà Nội"),
                new AddressSuggestion("p2", "KCN Quang Minh, Mê Linh, Hà Nội"));
        assertThat(second).isEqualTo(first).allSatisfy(s -> assertThat(s).isInstanceOf(AddressSuggestion.class));
        GOONG.verify(1, getRequestedFor(urlPathEqualTo("/Place/AutoComplete")));
        assertThat(Objects.requireNonNull(caches.getCache(CacheNames.ADDRESS_SUGGESTIONS))
                .get(("36 " + street).toLowerCase(Locale.forLanguageTag("vi")))).isNotNull();
    }

    @Test
    @DisplayName("The same picked place asked twice reaches Goong once; the cached place keeps its point to the digit")
    void placeComesFromTheCacheTheSecondTime() {
        String placeId = "place-" + UUID.randomUUID();
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail")).willReturn(okJson("""
                {"status":"OK","result":{"formatted_address":"Lô CN3, KCN Quang Minh, Mê Linh, Hà Nội",
                  "geometry":{"location":{"lat":21.1792345,"lng":105.7654321}},
                  "compound":{"province":"Hà Nội","commune":"Quang Minh"}}}""")));

        var first = suggestions.place(placeId);
        var second = suggestions.place(placeId);

        AddressSuggestionPlace expected = new AddressSuggestionPlace("Lô CN3, KCN Quang Minh, Mê Linh, Hà Nội",
                new BigDecimal("21.1792345"), new BigDecimal("105.7654321"), "Hà Nội", "Quang Minh");
        assertThat(first).contains(expected);
        assertThat(second).contains(expected);
        GOONG.verify(1, getRequestedFor(urlPathEqualTo("/Place/Detail")));
    }

    @Test
    @DisplayName("A place Goong gives no point is not cached: asked again, Goong is asked again")
    void noPlaceIsNotCached() {
        String placeId = "place-" + UUID.randomUUID();
        GOONG.stubFor(get(urlPathEqualTo("/Place/Detail"))
                .willReturn(okJson("{\"status\":\"OK\",\"result\":{\"formatted_address\":\"no point\"}}")));

        assertThat(suggestions.place(placeId)).isEmpty();
        assertThat(suggestions.place(placeId)).isEmpty();

        GOONG.verify(2, getRequestedFor(urlPathEqualTo("/Place/Detail")));
    }
}
