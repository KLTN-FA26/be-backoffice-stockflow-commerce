package com.stockflow.design;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.storage.Checksums;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.StorageException;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.service.DesignLibraryItemService;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The design library over HTTP (kltn-docs 12 §4.13, BR-27): the Sales Manager keeps groups and items, an item's SVG is
 * read by the server and stored, another file replaces the first one in the store as well, and the studio sees only what
 * is shown.
 */
@SecuredIntegrationTest
class DesignLibraryIntegrationTest {

    private static final String ITEMS = "/api/v1/design-library-items";
    private static final String GROUPS = "/api/v1/design-library-groups";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired DesignLibraryItemService service;
    @Autowired FileStorage storage;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean UploadInspection inspection;
    @MockitoSpyBean FileTransfers files;

    private UUID user;
    private String suffix;

    @BeforeEach
    void setUp() {
        user = tx.execute(s -> ReferenceRows.user(entityManager));
        suffix = UUID.randomUUID().toString().substring(0, 8);
        write("DELETE FROM design.design_library_item");
    }

    /** The pool does not auto-commit: a bare update would be rolled back. */
    private void write(String sql) {
        tx.executeWithoutResult(status -> jdbc.update(sql));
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

    private static byte[] svg(String... fills) {
        StringBuilder svg = new StringBuilder("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'>");
        for (int i = 0; i < fills.length; i++) {
            svg.append("<path fill='").append(fills[i]).append("' d='M0 0h100v").append(100 - 10 * i).append("H0z'/>");
        }
        return svg.append("</svg>").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static MockMultipartFile file(byte[] content) {
        return new MockMultipartFile("file", "Vòng lá.svg", "application/octet-stream", content);
    }

    private String group(String kind, String name) throws Exception {
        for (JsonNode group : call("SALES_MANAGER", get(GROUPS).param("kind", kind), 200).path("data")) {
            if (group.path("name").asText().equals(name)) {
                return group.path("id").asText();
            }
        }
        throw new AssertionError("No group " + name);
    }

    private MockMultipartHttpServletRequestBuilder creation(String kind, String group, String name, byte[] content) {
        return (MockMultipartHttpServletRequestBuilder) multipart(ITEMS).file(file(content)).param("kind", kind)
                .param("groupId", group).param("name", name).param("sortOrder", "10");
    }

    private JsonNode create(String kind, String group, String name, byte[] content) throws Exception {
        return call("SALES_MANAGER", creation(kind, group(kind, group), name, content), 201).path("data");
    }

    private MockHttpServletRequestBuilder redrawing(JsonNode item, byte[] content) {
        return multipart(HttpMethod.PUT, ITEMS + "/" + item.path("id").asText() + "/drawing").file(file(content))
                .param("version", item.path("version").asText());
    }

    private String sourceKey(JsonNode item) {
        return jdbc.queryForObject("SELECT source_key FROM design.design_library_item WHERE id = ?::uuid",
                String.class, item.path("id").asText());
    }

    private JsonNode show(JsonNode item) throws Exception {
        return call("SALES_MANAGER", body(post(ITEMS + "/" + item.path("id").asText() + "/activation"),
                Map.of("version", item.path("version").asLong())), 200).path("data");
    }

    private long storedFiles() {
        return storedKeys.stream().filter(storage::exists).count();
    }

    /** Every key a test's uploads were stored under, seen as they are prepared. */
    private final List<String> storedKeys = new ArrayList<>();

    private void watchUploads() {
        org.mockito.Mockito.doAnswer(call -> {
            var prepared = (com.stockflow.common.storage.PreparedFiles) call.callRealMethod();
            storedKeys.add(prepared.single().file().key());
            return prepared;
        }).when(files).prepare(any(), any(FileUpload.class));
    }

    @Test
    @DisplayName("The thirteen groups are there; one is added, renamed and never named twice in its kind")
    void groups() throws Exception {
        JsonNode backgrounds = call("SALES_MANAGER", get(GROUPS).param("kind", "BACKGROUND"), 200).path("data");
        assertThat(backgrounds.findValuesAsText("name")).startsWith("Hình học", "Sóng và kẻ", "Lá và hoa",
                "Cà phê và trà", "Trái cây", "Lễ Tết và Giáng sinh");
        assertThat(call("SALES_MANAGER", get(GROUPS).param("kind", "ELEMENT"), 200).path("data")
                .findValuesAsText("name")).contains("Hình cơ bản", "Khung và nhãn", "Mũi tên", "Đồ uống và bánh",
                "Lá và hoa", "Biểu tượng liên hệ", "Môi trường");

        JsonNode added = call("SALES_MANAGER", body(post(GROUPS), Map.of("kind", "BACKGROUND", "name",
                "  Thử " + suffix, "sortOrder", 900)), 201).path("data");
        assertThat(added.path("name").asText()).isEqualTo("Thử " + suffix);
        assertThat(added.path("itemCount").asLong()).isZero();
        JsonNode taken = call("SALES_MANAGER", body(post(GROUPS), Map.of("kind", "BACKGROUND", "name",
                "THỬ " + suffix)), 409);
        assertThat(taken.path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_NAME_TAKEN");
        assertThat(taken.path("fieldErrors").get(0).path("field").asText()).isEqualTo("name");
        assertThat(taken.path("fieldErrors").get(0).path("message").asText()).contains("đã được dùng");
        call("SALES_MANAGER", body(post(GROUPS), Map.of("kind", "ELEMENT", "name", "Thử " + suffix)), 201);
        assertThat(call("SALES_MANAGER", body(post(GROUPS), Map.of("kind", "ELEMENT", "name", "x".repeat(61))), 400)
                .path("errorCode").asText()).isEqualTo("VALIDATION_FAILED");

        String path = GROUPS + "/" + added.path("id").asText();
        JsonNode renamed = call("SALES_MANAGER", body(put(path), Map.of("name", "Đổi " + suffix, "version",
                added.path("version").asLong())), 200).path("data");
        assertThat(renamed.path("sortOrder").asInt()).as("left out, so kept").isEqualTo(900);
        assertThat(call("SALES_MANAGER", body(put(path), Map.of("name", "Nữa", "version",
                added.path("version").asLong())), 409).path("errorCode").asText()).isEqualTo("OPTIMISTIC_LOCK");
        assertThat(call("SALES_MANAGER", body(put(GROUPS + "/" + UUID.randomUUID()), Map.of("name", "Nữa", "version",
                0)), 404).path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Only the Sales Manager and the admin keep the library; a customer reads the studio's view")
    void permissions() throws Exception {
        for (String role : List.of("SALES_STAFF", "PRODUCTION_COORDINATOR", "CUSTOMER")) {
            call(role, get(GROUPS).param("kind", "ELEMENT"), 403);
            call(role, get(ITEMS).param("kind", "ELEMENT"), 403);
            call(role, body(post(GROUPS), Map.of("kind", "ELEMENT", "name", "x")), 403);
            call(role, delete(ITEMS + "/" + UUID.randomUUID()).param("version", "0"), 403);
        }
        call("SYSTEM_ADMIN", get(ITEMS).param("kind", "ELEMENT"), 200);
        call("CUSTOMER", get(ITEMS + "/studio").param("kind", "ELEMENT"), 200);
        call("WAREHOUSE_STAFF", get(ITEMS + "/studio").param("kind", "ELEMENT"), 403);
    }

    @Test
    @DisplayName("A text template is no item: every item route refuses the kind")
    void refusesTextTemplates() throws Exception {
        for (var request : List.of(get(ITEMS).param("kind", "TEXT"),
                multipart(ITEMS + "/readings").file(file(svg("#000000"))).param("kind", "TEXT"),
                creation("TEXT", group("TEXT", "Khuyến mãi"), "Chữ", svg("#000000")))) {
            JsonNode refused = call("SALES_MANAGER", request, 400);
            assertThat(refused.path("errorCode").asText()).isEqualTo("VALIDATION_FAILED");
            assertThat(refused.path("fieldErrors").get(0).path("field").asText()).isEqualTo("kind");
        }
        call("CUSTOMER", get(ITEMS + "/studio").param("kind", "TEXT"), 400);
    }

    @Test
    @DisplayName("An upload is read, stored and hidden; its file downloads again under its own name")
    void createsAnItem() throws Exception {
        byte[] content = svg("#1F4D3A", "#FF0000");
        JsonNode item = create("ELEMENT", "Lá và hoa", " Vòng lá ", content);
        assertThat(item.path("name").asText()).isEqualTo("Vòng lá");
        assertThat(item.path("status").asText()).isEqualTo("INACTIVE");
        assertThat(item.path("groupName").asText()).isEqualTo("Lá và hoa");
        assertThat(item.path("colourCount").asInt()).isEqualTo(2);
        assertThat(item.path("colours").get(0).asText()).as("covers most").isEqualTo("#FF0000");
        assertThat(item.path("shapes")).hasSize(2);
        assertThat(item.path("lastModifiedAt").asText()).isNotEmpty();

        String key = sourceKey(item);
        assertThat(key).startsWith("design-library/").endsWith(".svg");
        try (var stored = storage.download(key)) {
            assertThat(stored.readAllBytes()).isEqualTo(content);
        }
        assertThat(jdbc.queryForObject("SELECT source_sha256 FROM design.design_library_item WHERE id = ?::uuid",
                String.class, item.path("id").asText())).isEqualTo(Checksums.sha256Hex(content));
        doReturn(new DownloadLink("https://storage.example/signed", Instant.now().plusSeconds(300)))
                .when(files).downloadLink(anyString(), anyString());
        assertThat(call("SALES_MANAGER", get(ITEMS + "/" + item.path("id").asText() + "/source-url"), 200)
                .path("data").path("url").asText()).isEqualTo("https://storage.example/signed");
        verify(files).downloadLink(eq(key), eq("Vòng lá.svg"));
    }

    @Test
    @DisplayName("A file that cannot be used is refused with every reason in Vietnamese and leaves nothing behind")
    void refusesAFile() throws Exception {
        watchUploads();
        byte[] bad = ("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 9 9'><text>a</text>"
                + "<path d='M0 0h9v9z' stroke='red'/></svg>").getBytes(StandardCharsets.UTF_8);
        JsonNode refused = call("SALES_MANAGER", creation("ELEMENT", group("ELEMENT", "Mũi tên"), "Hỏng", bad), 422);
        assertThat(refused.path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_DRAWING_REFUSED");
        assertThat(refused.path("message").asText()).isEqualTo("File SVG này chưa dùng được cho kho mẫu");
        assertThat(refused.path("fieldErrors").findValuesAsText("field")).containsExactly("file", "file");
        assertThat(refused.path("fieldErrors").findValuesAsText("code")).containsExactly("TEXT", "STROKE");
        assertThat(refused.path("fieldErrors").get(1).path("message").asText()).contains("nét viền");

        JsonNode reading = call("SALES_MANAGER", multipart(ITEMS + "/readings").file(file(bad))
                .param("kind", "ELEMENT"), 200).path("data");
        assertThat(reading.has("drawing")).as("a null is left out").isFalse();
        assertThat(reading.path("problems").get(1).path("message").asText()).contains("nét viền");
        JsonNode many = call("SALES_MANAGER", multipart(ITEMS + "/readings").file(file(svg("#100000", "#200000",
                "#300000", "#400000", "#500000"))).param("kind", "ELEMENT"), 200).path("data");
        assertThat(many.path("problems").get(0).path("message").asText()).isEqualTo("Hình có 5 màu, tối đa 4 màu.");
        JsonNode good = call("SALES_MANAGER", multipart(ITEMS + "/readings").file(file(svg("#100000")))
                .param("kind", "ELEMENT"), 200).path("data");
        assertThat(good.path("problems")).isEmpty();
        assertThat(good.path("drawing").path("key").asText()).hasSize(64);

        call("SALES_MANAGER", creation("ELEMENT", group("ELEMENT", "Mũi tên"), "To", new byte[1024 * 1024 + 1]), 413);
        assertThat(storedKeys).as("nothing was ever stored").isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_library_item", Long.class)).isZero();
    }

    @Test
    @DisplayName("No row without its file, no file without its row")
    void fileAndRowGoTogether() throws Exception {
        watchUploads();
        create("ELEMENT", "Mũi tên", "Mũi tên", svg("#000000"));
        assertThat(call("SALES_MANAGER", creation("ELEMENT", group("ELEMENT", "Mũi tên"), "MŨI TÊN",
                svg("#111111")), 409).path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_NAME_TAKEN");
        assertThat(storedKeys).as("a taken name is refused before anything is stored").hasSize(1);
        JsonNode wrongGroup = call("SALES_MANAGER", creation("ELEMENT", group("BACKGROUND", "Trái cây"), "Khác",
                svg("#111111")), 404);
        assertThat(wrongGroup.path("errorCode").asText()).isEqualTo("DESIGN_LIBRARY_GROUP_NOT_FOUND");

        // The database refuses at the last moment: another request took the name between the check and the insert.
        String group = group("ELEMENT", "Mũi tên");
        org.mockito.Mockito.doAnswer(call -> {
            var prepared = (com.stockflow.common.storage.PreparedFiles) call.callRealMethod();
            storedKeys.add(prepared.single().file().key());
            write("UPDATE design.design_library_item SET name = 'Vừa lấy' WHERE name = 'Mũi tên'");
            return prepared;
        }).when(files).prepare(any(), any(FileUpload.class));
        call("SALES_MANAGER", creation("ELEMENT", group, "Vừa lấy", svg("#222222")), 409);
        assertThat(storedKeys).hasSize(2);
        assertThat(storedFiles()).as("the second upload was taken back").isEqualTo(1);

        doThrow(new StorageException("down", null)).when(files).prepare(any(), any(FileUpload.class));
        call("SALES_MANAGER", creation("ELEMENT", group, "Kho hỏng", svg("#222222")), 503);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_library_item", Long.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("Another file replaces the drawing and the stored file; the loser of two leaves nothing")
    void replacesTheFile() throws Exception {
        watchUploads();
        JsonNode item = create("ELEMENT", "Mũi tên", "Mũi tên", svg("#000000"));
        String first = sourceKey(item);
        JsonNode redrawn = call("SALES_MANAGER", redrawing(item, svg("#111111", "#EEEEEE")), 200).path("data");
        assertThat(redrawn.path("colourCount").asInt()).isEqualTo(2);
        assertThat(redrawn.path("version").asLong()).isGreaterThan(item.path("version").asLong());
        String second = sourceKey(item);
        assertThat(second).isNotEqualTo(first);
        assertThat(storage.exists(first)).isFalse();
        assertThat(storage.exists(second)).isTrue();

        // Read at the same version, written second: refused under the lock, after its file was stored.
        org.mockito.Mockito.doAnswer(call -> {
            var prepared = (com.stockflow.common.storage.PreparedFiles) call.callRealMethod();
            storedKeys.add(prepared.single().file().key());
            write("UPDATE design.design_library_item SET version = version + 1");
            return prepared;
        }).when(files).prepare(any(), any(FileUpload.class));
        assertThat(call("SALES_MANAGER", redrawing(redrawn, svg("#333333")), 409).path("errorCode").asText())
                .isEqualTo("OPTIMISTIC_LOCK");
        assertThat(storedKeys).hasSize(3);
        assertThat(storage.exists(storedKeys.get(2))).isFalse();
        assertThat(sourceKey(item)).isEqualTo(second);
        assertThat(storage.exists(second)).isTrue();
    }

    @Test
    @DisplayName("Renamed, moved, shown, hidden and deleted with its file")
    void editsAndDeletes() throws Exception {
        JsonNode item = create("ELEMENT", "Mũi tên", "Mũi tên", svg("#000000"));
        String path = ITEMS + "/" + item.path("id").asText();
        JsonNode moved = call("SALES_MANAGER", body(put(path), Map.of("name", "Mũi tên cong", "groupId",
                group("ELEMENT", "Môi trường"), "version", item.path("version").asLong())), 200).path("data");
        assertThat(moved.path("groupName").asText()).isEqualTo("Môi trường");
        assertThat(moved.path("sortOrder").asInt()).isEqualTo(10);
        JsonNode shown = show(moved);
        assertThat(shown.path("status").asText()).isEqualTo("ACTIVE");
        call("SALES_MANAGER", body(post(path + "/deactivation"), Map.of("version", moved.path("version").asLong())),
                409);
        JsonNode hidden = call("SALES_MANAGER", body(post(path + "/deactivation"), Map.of("version",
                shown.path("version").asLong())), 200).path("data");
        assertThat(hidden.path("status").asText()).isEqualTo("INACTIVE");

        String key = sourceKey(item);
        call("SALES_MANAGER", delete(path).param("version", "0"), 409);
        assertThat(storage.exists(key)).isTrue();
        call("SALES_MANAGER", delete(path).param("version", hidden.path("version").asText()), 204);
        assertThat(storage.exists(key)).isFalse();
        assertThat(call("SALES_MANAGER", delete(path).param("version", "0"), 404).path("errorCode").asText())
                .isEqualTo("DESIGN_LIBRARY_ITEM_NOT_FOUND");
    }

    @Test
    @DisplayName("The list filters by every column and sorts by every key")
    void lists() throws Exception {
        JsonNode coffee = create("BACKGROUND", "Cà phê và trà", "Hạt cà phê", svg("#4A2A1A", "#C98D4E"));
        create("BACKGROUND", "Lá và hoa", "Cành lá", svg("#1F4D3A"));
        create("BACKGROUND", "Trái cây", "100% cam", svg("#E9711C", "#F3B61F", "#2F6B3A"));
        create("ELEMENT", "Đồ uống và bánh", "Ly cà phê", svg("#000000"));
        show(coffee);

        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("sort", "name")))
                .containsExactly("100% cam", "Cành lá", "Hạt cà phê");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("q", "CA PHE"))).containsExactly("Hạt cà phê");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("q", "0%"))).containsExactly("100% cam");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("status", "ACTIVE")))
                .containsExactly("Hạt cà phê");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("colourCount", "3")))
                .containsExactly("100% cam");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("groupId", group("BACKGROUND", "Lá và hoa"))))
                .containsExactly("Cành lá");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("sort", "group,desc")))
                .containsExactly("100% cam", "Hạt cà phê", "Cành lá");
        assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("sort", "colourCount")))
                .containsExactly("Cành lá", "Hạt cà phê", "100% cam");
        for (String sort : List.of("status", "sortOrder", "lastModifiedAt,desc")) {
            assertThat(names(get(ITEMS).param("kind", "BACKGROUND").param("sort", sort))).hasSize(3);
        }
        call("SALES_MANAGER", get(ITEMS).param("kind", "BACKGROUND").param("sort", "sourceKey"), 400);
        call("SALES_MANAGER", get(ITEMS), 400);
    }

    private List<String> names(MockHttpServletRequestBuilder request) throws Exception {
        List<String> names = new ArrayList<>();
        call("SALES_MANAGER", request, 200).path("data").path("items").forEach(i -> names.add(i.path("name").asText()));
        return names;
    }

    @Test
    @DisplayName("The studio reads the shown items in order, their groups, and nothing about files or people")
    void studio() throws Exception {
        assertThat(call("CUSTOMER", get(ITEMS + "/studio").param("kind", "BACKGROUND"), 200).path("data").toString())
                .isEqualTo("{\"groups\":[],\"items\":[]}");
        JsonNode coffee = show(create("BACKGROUND", "Cà phê và trà", "Hạt cà phê", svg("#4A2A1A", "#C98D4E")));
        show(create("BACKGROUND", "Lá và hoa", "Cành lá", svg("#1F4D3A")));
        create("BACKGROUND", "Trái cây", "Cam chanh", svg("#E9711C"));
        show(create("ELEMENT", "Mũi tên", "Mũi tên", svg("#000000")));

        JsonNode data = call("CUSTOMER", get(ITEMS + "/studio").param("kind", "BACKGROUND"), 200).path("data");
        assertThat(data.path("groups").findValuesAsText("name")).containsExactly("Lá và hoa", "Cà phê và trà");
        assertThat(data.path("items").findValuesAsText("name")).containsExactly("Cành lá", "Hạt cà phê");
        JsonNode second = data.path("items").get(1);
        assertThat(second.path("groupId").asText()).isEqualTo(coffee.path("groupId").asText());
        assertThat(second.path("key").asText()).matches("[0-9a-f]{64}");
        assertThat(second.path("shapes").get(0).path("d").asText()).startsWith("M 0 0 L 1000 0");
        List<String> fields = new ArrayList<>();
        second.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("id", "groupId", "name", "key", "colours", "width", "height",
                "shapes");
    }

    @Test
    @DisplayName("The studio's read takes one statement however many items there are")
    void studioReadsOnce() throws Exception {
        for (int i = 0; i < 4; i++) {
            show(create("ELEMENT", i % 2 == 0 ? "Mũi tên" : "Lá và hoa", "Hình " + i, svg("#00000" + i)));
        }
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            statistics.clear();
            assertThat(service.shown(LibraryKind.ELEMENT)).hasSize(4)
                    .allSatisfy(item -> assertThat(item.groupName()).isNotBlank());
            assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
    }

    @Test
    @DisplayName("The sweep knows an item's file is somebody's")
    void theSweepKeepsAnItemsFile() throws Exception {
        String key = sourceKey(create("ELEMENT", "Mũi tên", "Mũi tên", svg("#000000")));
        assertThat(references.stream().filter(r -> r.categories()
                .contains(com.stockflow.common.storage.FileCategory.DESIGN_LIBRARY)).findFirst().orElseThrow()
                .referenced(com.stockflow.common.storage.FileCategory.DESIGN_LIBRARY,
                        List.of(key, "design-library/other.svg"))).containsExactly(key);
    }

    @Autowired List<com.stockflow.common.storage.StoredFileReferences> references;
}
