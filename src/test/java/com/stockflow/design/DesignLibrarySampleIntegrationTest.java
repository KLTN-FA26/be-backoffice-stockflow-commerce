package com.stockflow.design;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.common.json.CanonicalJson;
import com.stockflow.design.internal.service.DesignLibrarySampleService;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finished samples over HTTP (kltn-docs 12 §4.13 steps 51-53, BR-30), over the thirty the migration brings: the Sales
 * Manager puts new ones together from the library, every wrong part is answered on its field, and the studio reads only
 * what is shown. The seeded ones stay as they came; what a test adds is taken away after it.
 */
@SecuredIntegrationTest
@TestPropertySource(properties = ThreadStatements.PROPERTY)
class DesignLibrarySampleIntegrationTest {

    private static final String SAMPLES = "/api/v1/design-library-samples";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired DesignLibrarySampleService service;
    @MockitoBean JwtDecoder decoder;

    private UUID user;

    @BeforeEach
    void setUp() {
        user = tx.execute(s -> ReferenceRows.user(entityManager));
    }

    @AfterEach
    void takeAway() {
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM design.design_library_sample WHERE created_by IS DISTINCT FROM 'flyway'");
            jdbc.update("DELETE FROM design.design_library_item WHERE source_key LIKE 'design-library/thu/%'");
            jdbc.update("DELETE FROM design.design_library_sample_drawing WHERE shapes::text LIKE '%M 7 7%'");
        });
    }

    private JsonNode call(String role, MockHttpServletRequestBuilder request, int status) throws Exception {
        String token = UUID.randomUUID().toString();
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        var response = mvc.perform(request.header("Authorization", "Bearer " + token).header("Accept-Language", "vi"))
                .andReturn().getResponse();
        response.setCharacterEncoding("UTF-8");
        String text = response.getContentAsString();
        assertThat(response.getStatus()).as("HTTP status, body " + text).isEqualTo(status);
        return text.isEmpty() ? json.nullNode() : json.readTree(text);
    }

    private JsonNode manager(MockHttpServletRequestBuilder request, int status) throws Exception {
        return call("SALES_MANAGER", request, status).path("data");
    }

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType("application/json").content(json.writeValueAsString(body));
    }

    private MockHttpServletRequestBuilder at(JsonNode sample, String action) throws Exception {
        return body(post(SAMPLES + "/" + sample.path("id").asText() + action),
                Map.of("version", sample.path("version").asLong()));
    }

    /** An element of the library in two colours, as if its file had just been read. */
    private UUID item(String name, String path) {
        UUID id = UUID.randomUUID();
        String shapes = "[{\"slot\":0,\"rule\":\"nonzero\",\"d\":\"M 7 7 " + path + " Z\"},"
                + "{\"slot\":1,\"rule\":\"nonzero\",\"d\":\"M 7 7 L 9 9 L 7 9 Z\"}]";
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_library_item (id, kind, group_id, name, drawing_key, width, height, shapes,
                    colours, colour_count, source_key, source_name, source_size, source_sha256, status, sort_order,
                    version, created_at)
                SELECT ?, 'ELEMENT', (SELECT g.id FROM design.design_library_group g WHERE g.kind = 'ELEMENT' LIMIT 1),
                       ?, ?, 1000, 500, ?::jsonb, '["#111111","#222222"]', 2, ?, 'a.svg', 10, repeat('b', 64),
                       'INACTIVE', 0, 0, NOW()
                """, id, name, keyOf(1000, 500, shapes), shapes, "design-library/thu/" + id + ".svg"));
        return id;
    }

    private static String keyOf(double width, double height, String shapes) {
        return CanonicalJson.sha256Hex(CanonicalJson.canonicalize("{\"width\":" + width + ",\"height\":" + height
                + ",\"shapes\":" + shapes + "}"));
    }

    private static Map<String, Object> piece(String role, Object... more) {
        Map<String, Object> piece = new HashMap<>(Map.of("role", role, "inks", List.of("A", "B")));
        for (int i = 0; i + 1 < more.length; i += 2) {
            piece.put((String) more[i], more[i + 1]);
        }
        return piece;
    }

    private static Map<String, Object> form(String name, Object... pieces) {
        return new HashMap<>(Map.of("name", name, "layout", "STAND", "placements", Map.of("CUP", 5, "BAG", 7),
                "colours", Map.of("A", "#c8472f", "B", "#27406B", "C", "#E7A33A", "D", "#1F5B49"), "face", "slab",
                "nameInk", "B", "lineInk", "B", "pieces", List.of(pieces)));
    }

    @Test
    @DisplayName("The thirty samples of the studio's code are there and shown, each drawing under its own key")
    void seeded() throws Exception {
        JsonNode items = call("CUSTOMER", get(SAMPLES + "/studio"), 200).path("data").path("items");
        assertThat(items).hasSize(30);
        List<String> keys = new ArrayList<>();
        for (JsonNode sample : items) {
            sample.path("pieces").forEach(piece -> keys.add(piece.path("drawingKey").asText()));
        }
        assertThat(keys.stream().distinct()).hasSize(43);
        for (String key : keys.stream().distinct().toList()) {
            JsonNode drawing = call("CUSTOMER", get(SAMPLES + "/studio/drawings/" + key), 200).path("data");
            assertThat(drawing.path("key").asText()).isEqualTo(key);
            assertThat(keyOf(drawing.path("width").asDouble(), drawing.path("height").asDouble(),
                    drawing.path("shapes").toString())).isEqualTo(key);
        }
        JsonNode paper = find(items, "Cắt giấy");
        assertThat(paper.path("placements").toString()).isEqualTo("{\"CUP\":20,\"BOWL\":20,\"BAG\":30}");
        assertThat(paper.path("pieces")).hasSize(5);
        assertThat(paper.path("pieces").get(1).path("room").path("width").asDouble()).isEqualTo(0.71);
        assertThat(paper.has("status")).as("the back office's own business").isFalse();
        call("CUSTOMER", get(SAMPLES + "/studio/drawings/" + "0".repeat(64)), 404);
    }

    private static JsonNode find(JsonNode items, String name) {
        for (JsonNode item : items) {
            if (item.path("name").asText().equals(name)) {
                return item;
            }
        }
        throw new AssertionError("No sample " + name);
    }

    @Test
    @DisplayName("Every sample can be saved as it was read, and is the same sample then")
    void savedUnchanged() throws Exception {
        JsonNode page = manager(get(SAMPLES).param("size", "100"), 200);
        assertThat(page.path("items")).hasSize(30);
        for (JsonNode listed : page.path("items")) {
            String path = SAMPLES + "/" + listed.path("id").asText();
            JsonNode read = manager(get(path), 200);
            JsonNode kept = manager(body(put(path), read), 200);
            for (String own : List.of("version", "lastModifiedAt")) {
                ((ObjectNode) read).remove(own);
                ((ObjectNode) kept).remove(own);
            }
            assertThat(kept).as(listed.path("name").asText()).isEqualTo(read);
        }
    }

    @Test
    @DisplayName("A new sample copies its drawing from the library and keeps it when the item is gone")
    void copies() throws Exception {
        UUID leaf = item("Lá thử", "L 100 7 L 7 100");
        JsonNode sample = manager(body(post(SAMPLES), form(" Quán lá ", piece("STAND", "itemId", leaf))), 201);
        assertThat(sample.path("name").asText()).isEqualTo("Quán lá");
        assertThat(sample.path("status").asText()).isEqualTo("INACTIVE");
        assertThat(sample.path("colours").path("A").asText()).isEqualTo("#C8472F");
        JsonNode piece = sample.path("pieces").get(0);
        assertThat(piece.path("name").asText()).isEqualTo("Lá thử");
        assertThat(piece.path("width").asDouble()).isEqualTo(1000);
        assertThat(piece.path("height").asDouble()).isEqualTo(500);
        String key = piece.path("drawingKey").asText();

        tx.executeWithoutResult(s -> jdbc.update("DELETE FROM design.design_library_item WHERE id = ?", leaf));
        assertThat(manager(get(SAMPLES + "/drawings/" + key), 200).path("shapes")).hasSize(2);
        // Another sample takes the drawing from this one, as the composer does with "the frames of …".
        JsonNode twin = manager(body(post(SAMPLES), form("Quán lá 2",
                piece("STAND", "drawingKey", key, "name", "Lá"))), 201);
        assertThat(twin.path("pieces").get(0).path("height").asDouble()).isEqualTo(500);
        manager(body(post(SAMPLES), form("Quán lá 3", piece("STAND", "itemId", leaf))), 400);
    }

    @Test
    @DisplayName("A line of words is a copy of a text template")
    void says() throws Exception {
        UUID leaf = item("Lá thử", "L 100 7 L 7 100");
        Map<String, Object> part = new HashMap<>(Map.of("content", "Cảm ơn", "fontCode", "mali", "sizePt", 24,
                "bold", false, "italic", false, "align", "center", "letterSpacingEm", 0, "lineHeight", 1.2));
        part.putAll(Map.of("slot", 0, "xMm", 0));
        var line = piece("SAY", "text", Map.of("colours", List.of("#7a2e1d"), "parts", List.of(part)), "name",
                "Cảm ơn", "inks", List.of("C"));
        JsonNode refused = call("SALES_MANAGER", body(post(SAMPLES), form("Có câu", piece("STAND", "itemId", leaf),
                line)), 400);
        assertThat(refused.path("fieldErrors").findValuesAsText("field")).containsExactly("pieces[1].text.parts[0].yMm");

        part.put("yMm", 0);
        JsonNode sample = manager(body(post(SAMPLES), form("Có câu", piece("STAND", "itemId", leaf), line)), 201);
        JsonNode said = sample.path("pieces").get(1);
        assertThat(said.path("text").path("parts").get(0).path("content").asText()).isEqualTo("Cảm ơn");
        assertThat(said.has("drawingKey")).isFalse();
        assertThat(said.has("width")).isFalse();
        assertThat(manager(body(put(SAMPLES + "/" + sample.path("id").asText()), sample), 200).path("pieces"))
                .isEqualTo(sample.path("pieces"));
    }

    @Test
    @DisplayName("Every wrong value is answered in Vietnamese on its own field, and nothing is kept")
    void refuses() throws Exception {
        UUID leaf = item("Lá thử", "L 100 7 L 7 100");
        var form = form("Hỏng", piece("STAND", "itemId", leaf, "inks", List.of("A")),
                piece("STAND", "itemId", leaf, "drawingKey", "a".repeat(64)), piece("RING"));
        form.put("placements", Map.of());
        form.put("nameInk", "C");
        JsonNode refused = call("SALES_MANAGER", body(post(SAMPLES), form), 400);
        assertThat(refused.path("errorCode").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(refused.path("fieldErrors").findValuesAsText("field")).containsExactly("placements", "nameInk",
                "pieces[0].inks", "pieces[1].name", "pieces[1].drawingKey", "pieces[2].role", "pieces[2].name",
                "pieces[2].drawingKey", "pieces[2].room");
        assertThat(refused.path("fieldErrors").get(0).path("message").asText())
                .isEqualTo("Hãy chọn ít nhất một loại sản phẩm.");
        assertThat(refused.path("fieldErrors").get(2).path("message").asText())
                .isEqualTo("Hãy chọn vai trò cho đủ 2 màu của hình này.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_library_sample WHERE name = 'Hỏng'",
                Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_library_sample_drawing WHERE shapes::text "
                + "LIKE '%M 7 7%'", Long.class)).as("a drawing of a refused sample").isZero();
        call("SALES_MANAGER", body(post(SAMPLES), Map.of("name", "Trống")), 400);
    }

    @Test
    @DisplayName("Changed at its version, shown, hidden, deleted; a name is used once, whatever its case")
    void edits() throws Exception {
        UUID leaf = item("Lá thử", "L 100 7 L 7 100");
        JsonNode sample = manager(body(post(SAMPLES), form("Quán lá", piece("STAND", "itemId", leaf))), 201);
        String path = SAMPLES + "/" + sample.path("id").asText();
        assertThat(call("SALES_MANAGER", body(post(SAMPLES), form("CẮT GIẤY", piece("STAND", "itemId", leaf))), 409)
                .path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_NAME_TAKEN");

        var form = form("Quán lá", piece("STAND", "itemId", leaf));
        call("SALES_MANAGER", body(put(path), form), 400);
        form.put("version", sample.path("version").asLong());
        form.put("placements", Map.of("BOX", 0));
        JsonNode changed = manager(body(put(path), form), 200);
        assertThat(changed.path("placements").toString()).isEqualTo("{\"BOX\":0}");
        assertThat(call("SALES_MANAGER", body(put(path), form), 409).path("errorCode").asText())
                .isEqualTo("OPTIMISTIC_LOCK");

        JsonNode shown = manager(at(changed, "/activation"), 200);
        assertThat(shown.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(call("CUSTOMER", get(SAMPLES + "/studio"), 200).path("data").path("items")).hasSize(31);
        JsonNode hidden = manager(at(shown, "/deactivation"), 200);
        assertThat(call("CUSTOMER", get(SAMPLES + "/studio"), 200).path("data").path("items")).hasSize(30);
        call("SALES_MANAGER", delete(path).param("version", "0"), 409);
        call("SALES_MANAGER", delete(path).param("version", hidden.path("version").asText()), 204);
        call("SALES_MANAGER", get(path), 404);
    }

    private List<String> names(MockHttpServletRequestBuilder request) throws Exception {
        List<String> names = new ArrayList<>();
        manager(request.param("size", "100"), 200).path("items").forEach(i -> names.add(i.path("name").asText()));
        return names;
    }

    @Test
    @DisplayName("The list filters by every column and sorts by every key")
    void lists() throws Exception {
        assertThat(names(get(SAMPLES).param("q", "CAT GIAY"))).containsExactly("Cắt giấy");
        assertThat(names(get(SAMPLES).param("status", "INACTIVE"))).isEmpty();
        assertThat(names(get(SAMPLES).param("layout", "BAND"))).containsExactly("Khối hình");
        List<String> cups = names(get(SAMPLES).param("family", "CUP").param("sort", "cupPlace"));
        assertThat(cups).hasSize(jdbc.queryForObject(
                "SELECT count(*) FROM design.design_library_sample WHERE cup_place IS NOT NULL", Integer.class));
        assertThat(cups.indexOf("Cắt giấy")).as("place 20").isEqualTo(1);
        for (String family : List.of("BOWL", "BOX", "BAG")) {
            assertThat(names(get(SAMPLES).param("family", family))).isNotEmpty().hasSizeLessThanOrEqualTo(30);
        }
        for (String sort : List.of("name", "layout", "status", "bowlPlace", "boxPlace", "bagPlace,desc",
                "lastModifiedAt,desc")) {
            assertThat(names(get(SAMPLES).param("sort", sort))).hasSize(30);
        }
        call("SALES_MANAGER", get(SAMPLES).param("sort", "pieces"), 400);
    }

    @Test
    @DisplayName("Only the Sales Manager and the admin keep samples; a customer reads what is shown")
    void permissions() throws Exception {
        String id = manager(get(SAMPLES), 200).path("items").get(0).path("id").asText();
        for (String role : List.of("SALES_STAFF", "PRODUCTION_COORDINATOR", "CUSTOMER")) {
            call(role, get(SAMPLES), 403);
            call(role, get(SAMPLES + "/" + id), 403);
            call(role, get(SAMPLES + "/drawings/" + "a".repeat(64)), 403);
            call(role, body(post(SAMPLES), Map.of("name", "x")), 403);
            call(role, delete(SAMPLES + "/" + id).param("version", "0"), 403);
        }
        call("SYSTEM_ADMIN", get(SAMPLES), 200);
        call("WAREHOUSE_STAFF", get(SAMPLES + "/studio"), 403);
        call("WAREHOUSE_STAFF", get(SAMPLES + "/studio/drawings/" + "a".repeat(64)), 403);
    }

    @Test
    @DisplayName("The studio's read takes one statement however many samples there are")
    void studioReadsOnce() {
        ThreadStatements.reset();
        assertThat(service.shown()).hasSize(30);
        assertThat(ThreadStatements.count()).isEqualTo(1);
    }
}
