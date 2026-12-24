package com.stockflow.design;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.internal.service.DesignLibraryTextService;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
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

/**
 * Text templates over HTTP (kltn-docs 12 §4.13 steps 48-49, BR-28): the Sales Manager composes, shows, hides and
 * deletes them, every wrong part is answered on its field, and the studio reads only what is shown.
 */
@SecuredIntegrationTest
class DesignLibraryTextIntegrationTest {

    private static final String TEXTS = "/api/v1/design-library-texts";
    private static final String GROUPS = "/api/v1/design-library-groups";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired DesignLibraryTextService service;
    @MockitoBean JwtDecoder decoder;

    private UUID user;

    @BeforeEach
    void setUp() {
        user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(status -> jdbc.update("DELETE FROM design.design_library_text"));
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

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType("application/json").content(json.writeValueAsString(body));
    }

    private String group(String kind, String name) throws Exception {
        for (JsonNode group : call("SALES_MANAGER", get(GROUPS).param("kind", kind), 200).path("data")) {
            if (group.path("name").asText().equals(name)) {
                return group.path("id").asText();
            }
        }
        throw new AssertionError("No group " + name);
    }

    private static Map<String, Object> part(String content, String font, int slot) {
        return new HashMap<>(Map.of("content", content, "fontCode", font, "sizePt", 24, "bold", false, "italic",
                false, "align", "center", "letterSpacingEm", 0, "lineHeight", 1.2, "slot", slot));
    }

    private static Map<String, Object> at(Map<String, Object> part, double x, double y) {
        part.put("xMm", x);
        part.put("yMm", y);
        return part;
    }

    private Map<String, Object> form(String group, String name, List<String> colours, Object... parts)
            throws Exception {
        return new HashMap<>(Map.of("name", name, "groupId", group("TEXT", group), "sortOrder", 10, "colours",
                colours, "parts", List.of(parts)));
    }

    private JsonNode create(String group, String name, List<String> colours, Object... parts) throws Exception {
        return call("SALES_MANAGER", body(post(TEXTS), form(group, name, colours, parts)), 201).path("data");
    }

    private JsonNode thanks(String name) throws Exception {
        var outlined = at(part("Cảm ơn", "great-vibes", 0), 0, -6.5);
        outlined.put("outline", Map.of("slot", 1, "widthMm", 0.6));
        return create("Lời chào và cảm ơn", name, List.of("#7a2e1d", "#1F4D3A"), outlined,
                at(part("bạn đã ghé", "mali", 1), 1.25, 5));
    }

    private JsonNode show(JsonNode text) throws Exception {
        return call("SALES_MANAGER", body(post(TEXTS + "/" + text.path("id").asText() + "/activation"),
                Map.of("version", text.path("version").asLong())), 200).path("data");
    }

    @Test
    @DisplayName("A template is kept as sent, hidden, with its colours and fonts counted")
    void creates() throws Exception {
        JsonNode text = thanks(" Cảm ơn bạn ");
        assertThat(text.path("name").asText()).isEqualTo("Cảm ơn bạn");
        assertThat(text.path("status").asText()).isEqualTo("INACTIVE");
        assertThat(text.path("colours").toString()).isEqualTo("[\"#7A2E1D\",\"#1F4D3A\"]");
        assertThat(text.path("colourCount").asInt()).isEqualTo(2);
        assertThat(text.path("fontCodes").toString()).isEqualTo("[\"great-vibes\",\"mali\"]");

        JsonNode read = call("SALES_MANAGER", get(TEXTS + "/" + text.path("id").asText()), 200).path("data");
        JsonNode first = read.path("parts").get(0);
        assertThat(first.path("content").asText()).isEqualTo("Cảm ơn");
        assertThat(first.path("align").asText()).isEqualTo("center");
        assertThat(first.path("yMm").asDouble()).isEqualTo(-6.5);
        assertThat(first.path("outline").path("slot").asInt()).isEqualTo(1);
        assertThat(first.path("outline").path("widthMm").asDouble()).isEqualTo(0.6);
        assertThat(read.path("parts").get(1).has("outline")).isFalse();
        assertThat(read.path("parts").get(1).path("xMm").asDouble()).isEqualTo(1.25);
        assertThat(call("SALES_MANAGER", get(TEXTS + "/" + UUID.randomUUID()), 404).path("errorCode").asText())
                .isEqualTo("DESIGN_LIBRARY_ITEM_NOT_FOUND");
    }

    @Test
    @DisplayName("Every wrong value is answered in Vietnamese on its own field, and nothing is kept")
    void refuses() throws Exception {
        var bold = at(part("Khuyến mãi", "lobster", 0), 0, 0);
        bold.put("bold", true);
        var small = at(part("a", "mali", 5), 0, 0);
        small.put("sizePt", 2);
        JsonNode refused = call("SALES_MANAGER", body(post(TEXTS), form("Khuyến mãi", "Hỏng",
                List.of("#111111", "#222222"), bold, small)), 400);
        assertThat(refused.path("errorCode").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(refused.path("fieldErrors").findValuesAsText("field")).containsExactly("parts[0].bold",
                "parts[1].sizePt", "parts[1].slot", "colours[1]");
        assertThat(refused.path("fieldErrors").get(0).path("message").asText())
                .isEqualTo("Phông Lobster không có kiểu đậm.");
        assertThat(refused.path("fieldErrors").get(1).path("message").asText()).isEqualTo("Cỡ chữ từ 4 đến 400 pt.");

        var wrongGroup = form("Khuyến mãi", "Lạc nhóm", List.of("#111111"), at(part("a", "mali", 0), 0, 0));
        wrongGroup.put("groupId", group("ELEMENT", "Mũi tên"));
        assertThat(call("SALES_MANAGER", body(post(TEXTS), wrongGroup), 404).path("errorCode").asText())
                .isEqualTo("DESIGN_LIBRARY_GROUP_NOT_FOUND");
        assertThat(call("SALES_MANAGER", body(post(TEXTS), Map.of("name", "Trống", "groupId",
                group("TEXT", "Khuyến mãi"))), 400).path("fieldErrors").findValuesAsText("field"))
                .containsExactly("parts", "colours");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_library_text", Long.class)).isZero();
    }

    @Test
    @DisplayName("Changed at its version, shown, hidden, deleted; a name is used once, whatever its case")
    void edits() throws Exception {
        JsonNode text = thanks("Cảm ơn");
        thanks("Xin chào");
        String path = TEXTS + "/" + text.path("id").asText();
        assertThat(call("SALES_MANAGER", body(post(TEXTS), form("Khuyến mãi", "CẢM ƠN", List.of("#111111"),
                at(part("a", "mali", 0), 0, 0))), 409).path("errorCode").asText())
                .isEqualTo("DESIGN_LIBRARY_NAME_TAKEN");

        var form = form("Khuyến mãi", "Cảm ơn", List.of("#333333"), at(part("SALE", "bungee", 0), 0, 0));
        form.remove("sortOrder");
        call("SALES_MANAGER", body(put(path), form), 400);
        form.put("version", text.path("version").asLong());
        JsonNode changed = call("SALES_MANAGER", body(put(path), form), 200).path("data");
        assertThat(changed.path("groupName").asText()).isEqualTo("Khuyến mãi");
        assertThat(changed.path("sortOrder").asInt()).as("left out, so kept").isEqualTo(10);
        assertThat(changed.path("fontCodes").toString()).isEqualTo("[\"bungee\"]");
        assertThat(call("SALES_MANAGER", body(put(path), form), 409).path("errorCode").asText())
                .isEqualTo("OPTIMISTIC_LOCK");
        form.put("version", changed.path("version").asLong());
        form.put("name", "xin CHÀO");
        assertThat(call("SALES_MANAGER", body(put(path), form), 409).path("errorCode").asText())
                .isEqualTo("DESIGN_LIBRARY_NAME_TAKEN");

        JsonNode shown = show(changed);
        assertThat(shown.path("status").asText()).isEqualTo("ACTIVE");
        JsonNode hidden = call("SALES_MANAGER", body(post(path + "/deactivation"),
                Map.of("version", shown.path("version").asLong())), 200).path("data");
        assertThat(hidden.path("status").asText()).isEqualTo("INACTIVE");
        call("SALES_MANAGER", delete(path).param("version", "0"), 409);
        call("SALES_MANAGER", delete(path).param("version", hidden.path("version").asText()), 204);
        call("SALES_MANAGER", get(path), 404);
    }

    @Test
    @DisplayName("The list filters by every column and sorts by every key; a group counts its templates")
    void lists() throws Exception {
        show(thanks("Cảm ơn bạn"));
        create("Cà phê và trà", "Cà phê", List.of("#111111"), at(part("Cà phê", "bungee", 0), 0, 0));
        create("Cà phê và trà", "Trà 100%", List.of("#111111"), at(part("Trà", "mali", 0), 0, 0));

        assertThat(names(get(TEXTS).param("sort", "name"))).containsExactly("Cà phê", "Cảm ơn bạn", "Trà 100%");
        assertThat(names(get(TEXTS).param("q", "CA PHE"))).containsExactly("Cà phê");
        assertThat(names(get(TEXTS).param("q", "0%"))).containsExactly("Trà 100%");
        assertThat(names(get(TEXTS).param("status", "ACTIVE"))).containsExactly("Cảm ơn bạn");
        assertThat(names(get(TEXTS).param("colourCount", "2"))).containsExactly("Cảm ơn bạn");
        assertThat(names(get(TEXTS).param("fontCode", "mali").param("sort", "name")))
                .containsExactly("Cảm ơn bạn", "Trà 100%");
        String coffee = group("TEXT", "Cà phê và trà");
        assertThat(names(get(TEXTS).param("groupId", coffee))).hasSize(2);
        assertThat(names(get(TEXTS).param("sort", "group"))).startsWith("Cảm ơn bạn");
        for (String sort : List.of("colourCount", "status", "sortOrder", "lastModifiedAt,desc")) {
            assertThat(names(get(TEXTS).param("sort", sort))).hasSize(3);
        }
        call("SALES_MANAGER", get(TEXTS).param("sort", "parts"), 400);

        JsonNode groups = call("SALES_MANAGER", get(GROUPS).param("kind", "TEXT"), 200).path("data");
        assertThat(groups.findValuesAsText("name")).startsWith("Lời chào và cảm ơn", "Cà phê và trà",
                "Lễ Tết và Giáng sinh", "Khuyến mãi", "Tên quán và khẩu hiệu");
        assertThat(groups.get(1).path("itemCount").asLong()).isEqualTo(2);
        JsonNode added = call("SALES_MANAGER", body(post(GROUPS), Map.of("kind", "TEXT", "name",
                "Thử " + UUID.randomUUID().toString().substring(0, 8), "sortOrder", 900)), 201).path("data");
        assertThat(added.path("kind").asText()).isEqualTo("TEXT");
    }

    private List<String> names(MockHttpServletRequestBuilder request) throws Exception {
        List<String> names = new ArrayList<>();
        call("SALES_MANAGER", request, 200).path("data").path("items").forEach(i -> names.add(i.path("name").asText()));
        return names;
    }

    @Test
    @DisplayName("Only the Sales Manager and the admin keep templates; a customer reads what is shown")
    void permissionsAndStudio() throws Exception {
        JsonNode text = show(thanks("Cảm ơn"));
        thanks("Còn ẩn");
        for (String role : List.of("SALES_STAFF", "PRODUCTION_COORDINATOR", "CUSTOMER")) {
            call(role, get(TEXTS), 403);
            call(role, get(TEXTS + "/" + text.path("id").asText()), 403);
            call(role, body(post(TEXTS), Map.of("name", "x")), 403);
            call(role, delete(TEXTS + "/" + text.path("id").asText()).param("version", "0"), 403);
        }
        call("SYSTEM_ADMIN", get(TEXTS), 200);
        call("WAREHOUSE_STAFF", get(TEXTS + "/studio"), 403);

        JsonNode data = call("CUSTOMER", get(TEXTS + "/studio"), 200).path("data");
        assertThat(data.path("groups").findValuesAsText("name")).containsExactly("Lời chào và cảm ơn");
        assertThat(data.path("items").findValuesAsText("name")).containsExactly("Cảm ơn");
        List<String> fields = new ArrayList<>();
        data.path("items").get(0).fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("id", "groupId", "name", "colours", "parts");
    }

    @Test
    @DisplayName("The studio's read takes one statement however many templates there are")
    void studioReadsOnce() throws Exception {
        for (String name : List.of("Một", "Hai", "Ba")) {
            show(thanks(name));
        }
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            statistics.clear();
            assertThat(service.shown()).hasSize(3).allSatisfy(t -> assertThat(t.groupName()).isNotBlank());
            assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
    }
}
