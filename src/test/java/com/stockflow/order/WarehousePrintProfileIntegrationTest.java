package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.product.spi.PrintMethodWarehouses;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * What each warehouse prints, over HTTP (owner decision 2026-12-22, ADR-0023): declared by the Production Coordinator at
 * the version read, replaced whole, with the warehouse's own figures beside the methods'; and
 * {@link PrintMethodWarehouses}, which {@code order} answers. The methods are this test's own (sort order 990), so the
 * demo's are never touched, and so is the warehouse.
 */
@SecuredIntegrationTest
class WarehousePrintProfileIntegrationTest {

    private static final String JSON = "application/json";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PrintMethodWarehouses counts;

    private UUID user;
    private String suffix;
    private UUID first;
    private UUID second;
    private UUID inactive;
    private UUID warehouse;

    @BeforeEach
    void threeMethodsOfItsOwn() {
        user = tx.execute(s -> ReferenceRows.user(entityManager));
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        second = method("B", "ACTIVE", 992);
        first = method("A", "ACTIVE", 991);
        inactive = method("C", "INACTIVE", 993);
        warehouse = warehouse("A");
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

    private UUID warehouse(String letter) {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, prefix, status, address, map_unit, map_width,
                    map_height, version, created_at)
                VALUES (?, ?, ?, 'ACTIVE', '7 Kho Street', 'M', 50, 50, 0, NOW())""", id, "Kho thử " + letter + " " + suffix, letter
                + suffix.substring(0, 5)));
        return id;
    }

    private JsonNode call(MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
        return call("PRODUCTION_COORDINATOR", request, body, status);
    }

    private JsonNode call(String role, MockHttpServletRequestBuilder request, Object body, int status)
            throws Exception {
        if (body != null) {
            request.contentType(JSON).content(json.writeValueAsString(body));
        }
        var response = mvc.perform(request.header("Authorization", token(role))).andReturn()
                .getResponse();
        String text = response.getContentAsString();
        assertThat(response.getStatus()).as("HTTP status, body " + text).isEqualTo(status);
        return json.readTree(text);
    }

    private static String path(UUID warehouseId) {
        return "/api/v1/warehouse-print-profiles/" + warehouseId;
    }

    private static Map<String, Object> declaration(Long version, Integer leadDays, List<Map<String, Object>> methods) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("standardLeadDays", leadDays);
        body.put("printMethods", methods);
        return body;
    }

    private static Map<String, Object> prints(UUID method, Integer minOrderQuantity, Integer leadTimeDays) {
        Map<String, Object> declared = new LinkedHashMap<>();
        declared.put("id", method);
        declared.put("minOrderQuantity", minOrderQuantity);
        declared.put("leadTimeDays", leadTimeDays);
        return declared;
    }

    private static List<String> codes(JsonNode profile) {
        List<String> codes = new ArrayList<>();
        profile.path("printMethods").forEach(m -> codes.add(m.path("code").asText()));
        return codes;
    }

    @Test
    @DisplayName("a warehouse nothing was declared for prints nothing; declared, narrowed and cleared at the version "
            + "read, a stale version refused")
    void declaredReadNarrowedAndCleared() throws Exception {
        JsonNode none = call(get(path(warehouse)), null, 200).path("data");
        assertThat(none.path("printMethods")).isEmpty();
        assertThat(none.path("standardLeadDays").asInt()).isEqualTo(14);
        assertThat(none.path("version").isMissingNode() || none.path("version").isNull()).isTrue();

        JsonNode declared = call(put(path(warehouse)), declaration(null, 10,
                List.of(prints(second, null, null), prints(first, 500, null))), 200).path("data");
        assertThat(codes(declared)).as("in the methods' display order").containsExactly("PPA" + suffix, "PPB" + suffix);
        assertThat(declared.path("standardLeadDays").asInt()).isEqualTo(10);
        assertThat(declared.path("printMethods").get(0).path("minOrderQuantity").asInt()).isEqualTo(500);
        assertThat(declared.path("printMethods").get(0).path("effectiveMinOrderQuantity").asInt()).isEqualTo(500);
        assertThat(call(get(path(warehouse)), null, 200).path("data")).isEqualTo(declared);
        assertThat(call(get("/api/v1/warehouse-print-profiles"), null, 200).path("data")
                .findValuesAsText("warehouseId")).contains(warehouse.toString());

        assertThat(call(put(path(warehouse)), declaration(null, 10, List.of()), 409).path("errorCode").asText())
                .as("declared since: nothing declared yet is no longer what is stored").isEqualTo("OPTIMISTIC_LOCK");
        long version = declared.path("version").asLong();
        JsonNode narrowed = call(put(path(warehouse)), declaration(version, null, List.of(prints(first, null, 3))),
                200).path("data");
        assertThat(codes(narrowed)).containsExactly("PPA" + suffix);
        assertThat(narrowed.path("standardLeadDays").asInt()).as("none stated: the default").isEqualTo(14);
        assertThat(narrowed.path("version").asLong()).isGreaterThan(version);
        assertThat(jdbc.queryForMap("SELECT min_order_quantity, lead_time_days FROM ordering.warehouse_print_method "
                + "WHERE warehouse_id = ?", warehouse)).as("figures are replaced whole")
                .containsEntry("min_order_quantity", null).containsEntry("lead_time_days", 3);
        assertThat(call(put(path(warehouse)), declaration(version, null, List.of()), 409).path("errorCode").asText())
                .isEqualTo("OPTIMISTIC_LOCK");

        JsonNode cleared = call(put(path(warehouse)), declaration(narrowed.path("version").asLong(), 14, List.of()),
                200).path("data");
        assertThat(cleared.path("printMethods")).isEmpty();
    }

    @Test
    @DisplayName("refused: an unknown warehouse or method, a method switched off, one listed twice, figures out of "
            + "range; a method switched off after it was declared may stay")
    void refusals() throws Exception {
        assertThat(call(put(path(UUID.randomUUID())), declaration(null, 14, List.of()), 404).path("errorCode").asText())
                .isEqualTo("WAREHOUSE_NOT_FOUND");
        assertThat(call(put(path(warehouse)), declaration(null, 14, List.of(prints(UUID.randomUUID(), null, null))),
                404).path("errorCode").asText()).isEqualTo("PRINT_METHOD_NOT_FOUND");
        assertThat(call(put(path(warehouse)), declaration(null, 14, List.of(prints(first, null, null),
                prints(inactive, null, null))), 409).path("errorCode").asText()).isEqualTo("PRINT_METHOD_INACTIVE");
        for (Map<String, Object> wrong : List.of(
                declaration(null, 14, List.of(prints(first, null, null), prints(first, 5, null))),
                declaration(null, 14, List.of(prints(first, 0, null))),
                declaration(null, 14, List.of(prints(first, null, 366))),
                declaration(null, 0, List.of()), declaration(null, 14, null))) {
            assertThat(call(put(path(warehouse)), wrong, 400).path("errorCode").asText()).as(wrong.toString())
                    .isEqualTo("VALIDATION_FAILED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.warehouse_print_profile WHERE warehouse_id = ?",
                Long.class, warehouse)).as("a refusal writes nothing").isZero();

        long version = call(put(path(warehouse)), declaration(null, 14, List.of(prints(second, null, null))), 200)
                .path("data").path("version").asLong();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_methods SET status = 'INACTIVE' WHERE id = ?",
                second));
        JsonNode kept = call(put(path(warehouse)), declaration(version, 20, List.of(prints(second, null, null))), 200)
                .path("data");
        assertThat(kept.path("printMethods").get(0).path("status").asText()).isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("declared by the coordinator alone; read by the Sales Manager and the warehouse manager, not by Sales")
    void whoMay() throws Exception {
        for (String reader : List.of("SALES_MANAGER", "WAREHOUSE_MANAGER")) {
            call(reader, get(path(warehouse)), null, 200);
            call(reader, put(path(warehouse)), declaration(null, 14, List.of()), 403);
        }
        call("SALES_STAFF", get(path(warehouse)), null, 403);
        call("SALES_STAFF", get("/api/v1/warehouse-print-profiles"), null, 403);
    }

    @Test
    @DisplayName("product :: spi PrintMethodWarehouses: the warehouses printing each method, in one query")
    void warehousesCountedByMethod() throws Exception {
        call(put(path(warehouse)), declaration(null, 14, List.of(prints(first, null, null), prints(second, null,
                null))), 200);
        call(put(path(warehouse("B"))), declaration(null, 14, List.of(prints(first, null, null))), 200);
        warehouse("C");

        assertThat(counts.countByMethod(List.of(first, second, inactive)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(first, 2L, second, 1L));
        assertThat(counts.countByMethod(List.of())).isEmpty();
    }
}
