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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The workshops of the warehouses, over HTTP (owner decision 2026-12-22, ADR-0023): kept by the Production Coordinator at
 * the version read, the print methods replaced whole with the workshop's own figures beside the methods'; and
 * {@link PrintMethodWarehouses}, which {@code order} answers. The methods are this test's own (sort order 990), so the
 * demo's are never touched, and so is the warehouse.
 */
@SecuredIntegrationTest
class WorkshopIntegrationTest {

    private static final String JSON = "application/json";
    private static final String WORKSHOPS = "/api/v1/workshops";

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
        warehouse = warehouse("A", "ACTIVE");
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

    private UUID warehouse(String letter, String status) {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, prefix, status, address, map_unit, map_width,
                    map_height, version, created_at)
                VALUES (?, ?, ?, ?, '7 Kho Street', 'M', 50, 50, 0, NOW())""", id, "Kho thử " + letter + " " + suffix, letter
                + suffix.substring(0, 5), status));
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

    private static String path(String id, String action) {
        return WORKSHOPS + "/" + id + action;
    }

    private Map<String, Object> workshop(String number, Integer leadDays, List<Map<String, Object>> methods) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("warehouseId", warehouse);
        body.put("code", "x" + number + suffix);
        body.put("name", "Xưởng " + number);
        body.put("managerName", "Trần Quản Đốc");
        body.put("managerPhone", "0901 234 567");
        body.put("standardLeadDays", leadDays);
        body.put("printMethods", methods);
        return body;
    }

    /** {@code created} with these methods and lead days, at its own version. */
    private static Map<String, Object> changed(JsonNode created, Integer leadDays, List<Map<String, Object>> methods) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", created.path("version").asLong());
        body.put("name", created.path("name").asText());
        body.put("standardLeadDays", leadDays);
        body.put("printMethods", methods);
        return body;
    }

    private static String code(JsonNode refusal) {
        return refusal.path("errorCode").asText();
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
    @DisplayName("added in use, read, narrowed at the version read, taken out of use and back; a warehouse may have several")
    void addedChangedAndTakenOutOfUse() throws Exception {
        JsonNode added = call(post(WORKSHOPS), workshop("1", 10, List.of(prints(second, null, null),
                prints(first, 500, null))), 201).path("data");
        String id = added.path("id").asText();
        assertThat(added.path("code").asText()).isEqualTo("X1" + suffix);
        assertThat(added.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(codes(added)).as("in the methods' display order").containsExactly("PPA" + suffix, "PPB" + suffix);
        assertThat(added.path("standardLeadDays").asInt()).isEqualTo(10);
        assertThat(added.path("printMethods").get(0).path("minOrderQuantity").asInt()).isEqualTo(500);
        assertThat(added.path("printMethods").get(0).path("effectiveMinOrderQuantity").asInt()).isEqualTo(500);
        assertThat(added.path("usage").path("draftProductionOrders").asLong()).isZero();
        assertThat(call(get(path(id, "")), null, 200).path("data")).isEqualTo(added);

        String other = call(post(WORKSHOPS), workshop("2", null, List.of()), 201).path("data").path("id").asText();
        assertThat(call(get(WORKSHOPS + "?warehouseId=" + warehouse), null, 200).path("data").findValuesAsText("code"))
                .contains("X1" + suffix, "X2" + suffix);

        JsonNode narrowed = call(put(path(id, "")), changed(added, null, List.of(prints(first, null, 3))), 200)
                .path("data");
        assertThat(codes(narrowed)).containsExactly("PPA" + suffix);
        assertThat(narrowed.path("standardLeadDays").asInt()).as("none stated: the default").isEqualTo(14);
        assertThat(narrowed.path("managerName").isMissingNode() || narrowed.path("managerName").isNull())
                .as("replaced whole").isTrue();
        assertThat(jdbc.queryForMap("SELECT min_order_quantity, lead_time_days FROM ordering.workshop_print_method "
                + "WHERE workshop_id = ?::uuid", id)).as("figures are replaced whole")
                .containsEntry("min_order_quantity", null).containsEntry("lead_time_days", 3);
        assertThat(code(call(put(path(id, "")), changed(added, null, List.of()), 409))).as("changed since it was read")
                .isEqualTo("OPTIMISTIC_LOCK");

        Map<String, Object> version = Map.of("version", narrowed.path("version").asLong());
        JsonNode out = call(post(path(id, "/deactivation")), version, 200).path("data");
        assertThat(out.path("status").asText()).isEqualTo("INACTIVE");
        assertThat(code(call(post(path(id, "/activation")), version, 409))).isEqualTo("OPTIMISTIC_LOCK");
        assertThat(ids(WORKSHOPS + "?status=ACTIVE&warehouseId=" + warehouse)).containsExactly(other);
        assertThat(call(post(path(id, "/activation")), Map.of("version", out.path("version").asLong()), 200)
                .path("data").path("status").asText()).isEqualTo("ACTIVE");
    }

    private List<String> ids(String url) throws Exception {
        List<String> ids = new ArrayList<>();
        call(get(url), null, 200).path("data").forEach(w -> ids.add(w.path("id").asText()));
        return ids;
    }

    @Test
    @DisplayName("refused: a warehouse unknown or out of use, a code or name taken, an unknown method, one switched off, one "
            + "listed twice, figures out of range; a method switched off after it was declared may stay")
    void refusals() throws Exception {
        for (UUID wrong : List.of(UUID.randomUUID(), warehouse("I", "INACTIVE"))) {
            Map<String, Object> elsewhere = workshop("0", 14, List.of());
            elsewhere.put("warehouseId", wrong);
            assertThat(code(call(post(WORKSHOPS), elsewhere, 404))).isEqualTo("WAREHOUSE_NOT_FOUND");
        }
        assertThat(code(call(post(WORKSHOPS), workshop("0", 14, List.of(prints(UUID.randomUUID(), null, null))), 404)))
                .isEqualTo("PRINT_METHOD_NOT_FOUND");
        assertThat(code(call(post(WORKSHOPS), workshop("0", 14, List.of(prints(first, null, null),
                prints(inactive, null, null))), 409))).isEqualTo("PRINT_METHOD_INACTIVE");
        for (Map<String, Object> wrong : List.of(
                workshop("0", 14, List.of(prints(first, null, null), prints(first, 5, null))),
                workshop("0", 14, List.of(prints(first, 0, null))),
                workshop("0", 14, List.of(prints(first, null, 366))),
                workshop("0", 0, List.of()), workshop("0", 14, null), workshop("Ư", 14, List.of()))) {
            assertThat(code(call(post(WORKSHOPS), wrong, 400))).as(wrong.toString()).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(ids(WORKSHOPS + "?warehouseId=" + warehouse)).as("a refusal writes nothing").isEmpty();
        assertThat(code(call(get(path(UUID.randomUUID().toString(), "")), null, 404))).isEqualTo("WORKSHOP_NOT_FOUND");

        JsonNode added = call(post(WORKSHOPS), workshop("1", 14, List.of(prints(second, null, null))), 201).path("data");
        Map<String, Object> sameCode = workshop("1", 14, List.of());
        sameCode.put("name", "Xưởng khác");
        assertThat(code(call(post(WORKSHOPS), sameCode, 409))).isEqualTo("WORKSHOP_CODE_TAKEN");
        Map<String, Object> sameName = workshop("2", 14, List.of());
        sameName.put("name", "XƯỞNG 1");
        assertThat(code(call(post(WORKSHOPS), sameName, 409))).as("whatever its case").isEqualTo("WORKSHOP_NAME_TAKEN");

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_methods SET status = 'INACTIVE' WHERE id = ?",
                second));
        JsonNode kept = call(put(path(added.path("id").asText(), "")), changed(added, 20,
                List.of(prints(second, null, null))), 200).path("data");
        assertThat(kept.path("printMethods").get(0).path("status").asText()).isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("kept by the coordinator alone; read by the Sales Manager and the warehouse manager, not by Sales")
    void whoMay() throws Exception {
        JsonNode added = call(post(WORKSHOPS), workshop("1", 14, List.of()), 201).path("data");
        String id = added.path("id").asText();
        for (String reader : List.of("SALES_MANAGER", "WAREHOUSE_MANAGER")) {
            call(reader, get(path(id, "")), null, 200);
            call(reader, post(WORKSHOPS), workshop("2", 14, List.of()), 403);
            call(reader, put(path(id, "")), changed(added, 14, List.of()), 403);
            call(reader, post(path(id, "/deactivation")), Map.of("version", 0), 403);
        }
        call("SALES_STAFF", get(path(id, "")), null, 403);
        call("SALES_STAFF", get(WORKSHOPS), null, 403);
    }

    @Test
    @DisplayName("product :: spi PrintMethodWarehouses: the warehouses with a workshop printing each method, each once")
    void warehousesCountedByMethod() throws Exception {
        call(post(WORKSHOPS), workshop("1", 14, List.of(prints(first, null, null), prints(second, null, null))), 201);
        call(post(WORKSHOPS), workshop("2", 14, List.of(prints(first, null, null))), 201);
        Map<String, Object> elsewhere = workshop("3", 14, List.of(prints(first, null, null)));
        elsewhere.put("warehouseId", warehouse("B", "ACTIVE"));
        call(post(WORKSHOPS), elsewhere, 201);
        warehouse("C", "ACTIVE");

        assertThat(counts.countByMethod(List.of(first, second, inactive)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(first, 2L, second, 1L));
        assertThat(counts.countByMethod(List.of())).isEmpty();
    }
}
