package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.product.spi.PrintMethodProducers;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Task 3.5 over HTTP (design-3d-print plan §3.6, data design c16): a producer declares the print methods it can do -
 * registered with them, read back by code and name, kept by an edit that leaves them out, cleared by an empty list, its
 * version moved by a change of them alone; only an ACTIVE method is newly declared. And {@code product :: spi}
 * {@link PrintMethodProducers}, which order now answers. The methods are this test's own (sort order 990), so the
 * counts are exact and no other test sees a change.
 */
@SecuredIntegrationTest
class ProducerPrintMethodsIntegrationTest {

    private static final String JSON = "application/json";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PrintMethodProducers producerCounts;

    private UUID user;
    private String suffix;
    private UUID first;
    private UUID second;
    private UUID inactive;

    @BeforeEach
    void threeMethodsOfItsOwn() {
        user = tx.execute(s -> ReferenceRows.user(entityManager));
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        second = method("B", "ACTIVE", 992);
        first = method("A", "ACTIVE", 991);
        inactive = method("C", "INACTIVE", 993);
    }

    private UUID method(String letter, String status, int sortOrder) {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO product.print_methods (id, code, name, ink_mode, max_colours, white_ink, white_counts,
                                                   white_underbase, tone_mode, min_line_mm, min_text_pt,
                                                   min_reverse_line_mm, min_reverse_text_pt, status, sort_order,
                                                   plate_reuse)
                VALUES (?, ?, ?, 'SPOT', 2, FALSE, FALSE, FALSE, 'SOLID', 0.3, 7, 0.4, 9, ?, ?, 'REUSABLE')""",
                id, "PP" + letter + suffix, "In thử " + letter + " " + suffix, status, sortOrder));
        return id;
    }

    private String token(String role) {
        String token = UUID.randomUUID().toString();
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + token;
    }

    private JsonNode call(MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
        if (body != null) {
            request.contentType(JSON).content(json.writeValueAsString(body));
        }
        var response = mvc.perform(request.header("Authorization", token("PRODUCTION_COORDINATOR"))).andReturn()
                .getResponse();
        String text = response.getContentAsString();
        assertThat(response.getStatus()).as("HTTP status, body " + text).isEqualTo(status);
        return json.readTree(text);
    }

    private Map<String, Object> producer(String code, List<UUID> printMethodIds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("name", "Xuong in " + code);
        body.put("channel", "PDF");
        body.put("address", "12 Duong so 3, KCN Song Than, Di An, Binh Duong");
        body.put("latitude", 10.9042);
        body.put("longitude", 106.7623);
        if (printMethodIds != null) {
            body.put("printMethodIds", printMethodIds);
        }
        return body;
    }

    private static List<String> codes(JsonNode producer) {
        List<String> codes = new ArrayList<>();
        producer.path("printMethods").forEach(m -> codes.add(m.path("code").asText()));
        return codes;
    }

    @Test
    @DisplayName("registered with its methods, read by code and name; an edit leaving them out keeps them, [] clears")
    void roundTrip() throws Exception {
        JsonNode created = call(post("/api/v1/producers"), producer("PM-" + suffix, List.of(second, first)), 201)
                .path("data");
        UUID id = UUID.fromString(created.path("id").asText());
        assertThat(codes(created)).as("in display order").containsExactly("PPA" + suffix, "PPB" + suffix);
        assertThat(created.path("address").asText()).as("quote rework 18/12: the address goods are collected from")
                .isEqualTo("12 Duong so 3, KCN Song Than, Di An, Binh Duong");
        assertThat(created.path("printMethods").get(0).path("name").asText()).isEqualTo("In thử A " + suffix);
        assertThat(created.path("printMethods").get(0).path("status").asText()).isEqualTo("ACTIVE");

        JsonNode read = call(get("/api/v1/producers/" + id), null, 200).path("data");
        assertThat(codes(read)).containsExactly("PPA" + suffix, "PPB" + suffix);
        JsonNode listed = call(get("/api/v1/producers").param("q", "PM-" + suffix), null, 200).path("data")
                .path("items");
        assertThat(listed).hasSize(1);
        assertThat(codes(listed.get(0))).containsExactly("PPA" + suffix, "PPB" + suffix);

        Map<String, Object> rename = producer(null, null);
        rename.put("name", "Xuong moi " + suffix);
        rename.put("version", read.path("version").asLong());
        JsonNode renamed = call(put("/api/v1/producers/" + id), rename, 200).path("data");
        assertThat(renamed.path("name").asText()).isEqualTo("Xuong moi " + suffix);
        assertThat(codes(renamed)).as("absent keeps them").containsExactly("PPA" + suffix, "PPB" + suffix);

        Map<String, Object> narrow = producer(null, List.of(first));
        narrow.put("name", "Xuong moi " + suffix);
        narrow.put("version", renamed.path("version").asLong());
        JsonNode narrowed = call(put("/api/v1/producers/" + id), narrow, 200).path("data");
        assertThat(codes(narrowed)).containsExactly("PPA" + suffix);
        assertThat(narrowed.path("version").asLong()).as("a change of the methods alone moves the version")
                .isGreaterThan(renamed.path("version").asLong());
        assertThat(jdbc.queryForObject("SELECT last_modified_at IS NOT NULL FROM ordering.producer WHERE id = ?",
                Boolean.class, id)).isTrue();

        Map<String, Object> stale = producer(null, List.of(second));
        stale.put("name", "Xuong moi " + suffix);
        stale.put("version", renamed.path("version").asLong());
        assertThat(call(put("/api/v1/producers/" + id), stale, 409).path("errorCode").asText())
                .isEqualTo("OPTIMISTIC_LOCK");

        Map<String, Object> clear = producer(null, List.of());
        clear.put("name", "Xuong moi " + suffix);
        clear.put("version", narrowed.path("version").asLong());
        JsonNode cleared = call(put("/api/v1/producers/" + id), clear, 200).path("data");
        assertThat(cleared.path("printMethods").isArray()).isTrue();
        assertThat(cleared.path("printMethods")).as("none declared: every method").isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.producer_print_method WHERE producer_id = ?",
                Long.class, id)).isZero();
    }

    @Test
    @DisplayName("only an ACTIVE method is newly declared (409 PRINT_METHOD_INACTIVE, 404 PRINT_METHOD_NOT_FOUND); "
            + "one switched off after it was declared stays through an edit")
    void onlyActiveMethodsAreDeclared() throws Exception {
        assertThat(call(post("/api/v1/producers"), producer("PI-" + suffix, List.of(first, inactive)), 409)
                .path("errorCode").asText()).isEqualTo("PRINT_METHOD_INACTIVE");
        assertThat(call(post("/api/v1/producers"), producer("PN-" + suffix, List.of(UUID.randomUUID())), 404)
                .path("errorCode").asText()).isEqualTo("PRINT_METHOD_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.producer WHERE code IN (?, ?)", Long.class,
                "PI-" + suffix, "PN-" + suffix)).as("nothing written").isZero();

        JsonNode created = call(post("/api/v1/producers"), producer("PS-" + suffix, List.of(second)), 201)
                .path("data");
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_methods SET status = 'INACTIVE' WHERE id = ?",
                second));
        Map<String, Object> edit = producer(null, List.of(second, first));
        edit.put("name", "Xuong sau " + suffix);
        edit.put("version", created.path("version").asLong());
        JsonNode edited = call(put("/api/v1/producers/" + created.path("id").asText()), edit, 200).path("data");
        assertThat(codes(edited)).containsExactly("PPA" + suffix, "PPB" + suffix);
        assertThat(edited.path("printMethods").get(1).path("status").asText()).isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("its own minimum and lead time per method: shown with those in force (own, else the method's), kept "
            + "by printMethodIds, replaced whole by printMethods; refusals")
    void ownFiguresPerMethod() throws Exception {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_methods SET min_order_quantity = 2000, "
                + "lead_time_days = 9 WHERE id = ?", first));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_methods SET lead_time_days = 4 WHERE id = ?",
                second));
        Map<String, Object> body = producer("PF-" + suffix, null);
        body.put("printMethods", List.of(Map.of("id", first, "minOrderQuantity", 500), Map.of("id", second)));
        JsonNode created = call(post("/api/v1/producers"), body, 201).path("data");
        UUID id = UUID.fromString(created.path("id").asText());
        JsonNode a = created.path("printMethods").get(0);
        assertThat(a.path("code").asText()).isEqualTo("PPA" + suffix);
        assertThat(a.path("minOrderQuantity").asInt()).isEqualTo(500);
        assertThat(a.has("leadTimeDays")).as("not stated (nulls are left out)").isFalse();
        assertThat(a.path("effectiveMinOrderQuantity").asInt()).isEqualTo(500);
        assertThat(a.path("effectiveLeadTimeDays").asInt()).as("the method's").isEqualTo(9);
        JsonNode b = created.path("printMethods").get(1);
        assertThat(b.has("minOrderQuantity")).isFalse();
        assertThat(b.has("effectiveMinOrderQuantity")).as("neither states one").isFalse();
        assertThat(b.path("effectiveLeadTimeDays").asInt()).isEqualTo(4);

        Map<String, Object> narrow = producer(null, List.of(first));
        narrow.put("name", "Xuong " + suffix);
        narrow.put("version", created.path("version").asLong());
        JsonNode narrowed = call(put("/api/v1/producers/" + id), narrow, 200).path("data");
        assertThat(codes(narrowed)).containsExactly("PPA" + suffix);
        assertThat(narrowed.path("printMethods").get(0).path("minOrderQuantity").asInt())
                .as("printMethodIds keeps the figures of a method it keeps").isEqualTo(500);

        Map<String, Object> restate = producer(null, null);
        restate.put("name", "Xuong " + suffix);
        restate.put("version", narrowed.path("version").asLong());
        restate.put("printMethods", List.of(Map.of("id", first, "leadTimeDays", 3)));
        JsonNode restated = call(put("/api/v1/producers/" + id), restate, 200).path("data");
        JsonNode only = restated.path("printMethods").get(0);
        assertThat(only.has("minOrderQuantity")).as("replaced whole: its 500 is gone").isFalse();
        assertThat(only.path("effectiveMinOrderQuantity").asInt()).isEqualTo(2000);
        assertThat(only.path("leadTimeDays").asInt()).isEqualTo(3);
        assertThat(restated.path("version").asLong()).as("a change of the figures alone moves the version")
                .isGreaterThan(narrowed.path("version").asLong());
        assertThat(jdbc.queryForList("SELECT min_order_quantity, lead_time_days FROM ordering.producer_print_method "
                + "WHERE producer_id = ?", id)).singleElement().satisfies(row -> {
                    assertThat(row.get("min_order_quantity")).isNull();
                    assertThat(row.get("lead_time_days")).isEqualTo(3);
                });

        Map<String, Object> both = producer(null, List.of(first));
        both.put("name", "Xuong " + suffix);
        both.put("version", restated.path("version").asLong());
        both.put("printMethods", List.of(Map.of("id", first)));
        assertThat(call(put("/api/v1/producers/" + id), both, 400).path("errorCode").asText())
                .isEqualTo("VALIDATION_FAILED");
        Map<String, Object> twice = producer(null, null);
        twice.put("name", "Xuong " + suffix);
        twice.put("version", restated.path("version").asLong());
        twice.put("printMethods", List.of(Map.of("id", first), Map.of("id", first)));
        assertThat(call(put("/api/v1/producers/" + id), twice, 400).path("errorCode").asText())
                .isEqualTo("VALIDATION_FAILED");
        Map<String, Object> zero = producer(null, null);
        zero.put("name", "Xuong " + suffix);
        zero.put("version", restated.path("version").asLong());
        zero.put("printMethods", List.of(Map.of("id", first, "minOrderQuantity", 0, "leadTimeDays", 366)));
        assertThat(call(put("/api/v1/producers/" + id), zero, 400).path("errorCode").asText())
                .isEqualTo("VALIDATION_FAILED");
        Map<String, Object> inactiveOne = producer(null, null);
        inactiveOne.put("name", "Xuong " + suffix);
        inactiveOne.put("version", restated.path("version").asLong());
        inactiveOne.put("printMethods", List.of(Map.of("id", inactive, "minOrderQuantity", 10)));
        assertThat(call(put("/api/v1/producers/" + id), inactiveOne, 409).path("errorCode").asText())
                .isEqualTo("PRINT_METHOD_INACTIVE");
    }

    @Test
    @DisplayName("quote rework 18/12: the address is required on register and edit (400), 1-500 characters")
    void addressIsRequired() throws Exception {
        Map<String, Object> body = producer("PAD-" + suffix, null);
        body.remove("address");
        call(post("/api/v1/producers"), body, 400);
        body.put("address", " ");
        call(post("/api/v1/producers"), body, 400);
        body.put("address", "x".repeat(501));
        call(post("/api/v1/producers"), body, 400);
        body.put("address", "Lo B2, KCN Tan Tao");
        JsonNode created = call(post("/api/v1/producers"), body, 201).path("data");
        Map<String, Object> edit = producer("PAD-" + suffix, null);
        edit.put("version", created.path("version").asLong());
        edit.put("address", "Lo C7, KCN Tan Tao");
        JsonNode edited = call(put("/api/v1/producers/" + created.path("id").asText()), edit, 200).path("data");
        assertThat(edited.path("address").asText()).isEqualTo("Lo C7, KCN Tan Tao");
        edit.remove("address");
        call(put("/api/v1/producers/" + created.path("id").asText()), edit, 400);
    }

    @Test
    @DisplayName("19/12: the address's Goong point is required with it on register and edit, in range, and read back")
    void coordinatesAreRequired() throws Exception {
        Map<String, Object> body = producer("PGEO-" + suffix, null);
        for (String missing : List.of("latitude", "longitude")) {
            Map<String, Object> without = new LinkedHashMap<>(body);
            without.remove(missing);
            assertThat(call(post("/api/v1/producers"), without, 400).path("errorCode").asText())
                    .as("no " + missing).isEqualTo("VALIDATION_FAILED");
        }
        for (Map.Entry<String, Object> outOfRange : Map.<String, Object>of("latitude", 90.5, "longitude", -180.01)
                .entrySet()) {
            Map<String, Object> wrong = new LinkedHashMap<>(body);
            wrong.put(outOfRange.getKey(), outOfRange.getValue());
            call(post("/api/v1/producers"), wrong, 400);
        }
        JsonNode created = call(post("/api/v1/producers"), body, 201).path("data");
        assertThat(created.path("latitude").decimalValue()).isEqualByComparingTo("10.9042");
        assertThat(created.path("longitude").decimalValue()).isEqualByComparingTo("106.7623");

        String id = created.path("id").asText();
        Map<String, Object> edit = producer(null, null);
        edit.put("version", created.path("version").asLong());
        edit.put("address", "Lo B2, KCN Tan Tao, Binh Tan, TP Ho Chi Minh");
        edit.remove("longitude");
        call(put("/api/v1/producers/" + id), edit, 400);
        edit.put("latitude", 10.7536781);
        edit.put("longitude", 106.5904);
        JsonNode edited = call(put("/api/v1/producers/" + id), edit, 200).path("data");
        assertThat(edited.path("latitude").decimalValue()).as("kept at 6 places, as stored")
                .isEqualByComparingTo("10.753678");
        assertThat(edited.path("longitude").decimalValue()).isEqualByComparingTo("106.5904");
        JsonNode read = call(get("/api/v1/producers/" + id), null, 200).path("data");
        assertThat(read.path("latitude").decimalValue()).isEqualByComparingTo("10.753678");
    }

    @Test
    @DisplayName("product :: spi PrintMethodProducers: the producers declaring each method, in one query")
    void producersCountedByMethod() throws Exception {
        call(post("/api/v1/producers"), producer("PC1-" + suffix, List.of(first, second)), 201);
        call(post("/api/v1/producers"), producer("PC2-" + suffix, List.of(first)), 201);
        call(post("/api/v1/producers"), producer("PC3-" + suffix, null), 201);

        assertThat(producerCounts.countByMethod(List.of(first, second, inactive)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(first, 2L, second, 1L));
        assertThat(producerCounts.countByMethod(List.of())).isEmpty();
    }
}
