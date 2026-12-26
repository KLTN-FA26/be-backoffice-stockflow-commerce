package com.stockflow.product;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Print materials as data (product owner, 2026-12-20): the six the code knew are seeded with their bases, a new one is
 * a row a print product type may take at once, a change of base needs a reason, an INACTIVE one is refused where it is
 * newly used, and every change is a history row of tier MATERIAL. A code belongs to one shape: the same paper on a bag
 * and on a box is two rows (2026-12-26).
 */
@SecuredIntegrationTest
class PrintMaterialIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private PrintRuleApi api;
    private String suffix;

    @BeforeEach
    void setUp() {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        api = new PrintRuleApi(mvc, decoder, json, user);
        suffix = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
    }

    private JsonNode createCupMaterial(String code, String tone, int status) throws Exception {
        return createMaterial("CUP", code, "Chất liệu thử " + code, tone, status);
    }

    private JsonNode createMaterial(String shape, String code, String name, String tone, int status) throws Exception {
        return api.call("SALES_MANAGER", api.body(post("/api/v1/print-materials"), Map.of("code", code,
                "shape", shape, "name", name, "tone", tone, "sortOrder", 900)), status);
    }

    @Test
    @DisplayName("The six materials the code knew are seeded with the bases its rules gave them, and the box's board")
    void seeded() throws Exception {
        JsonNode list = api.data("SALES_MANAGER", get("/api/v1/print-materials"), 200);
        Map<String, String> tones = new HashMap<>();
        Map<String, String> shapes = new HashMap<>();
        list.forEach(m -> {
            tones.put(m.path("code").asText(), m.path("tone").asText());
            shapes.put(m.path("code").asText(), m.path("shape").asText());
        });
        assertThat(tones).containsEntry("paper-white", "WHITE").containsEntry("kraft", "DARK")
                .containsEntry("pet-clear", "OTHER").containsEntry("pp", "OTHER")
                .containsEntry("kraft-brown", "DARK").containsEntry("kraft-white", "WHITE");
        assertThat(shapes).containsEntry("pp", "CUP").containsEntry("kraft-brown", "BAG");
        // The one code two shapes have from the start: a bag's paper and a box's board.
        Map<String, String> whiteKraft = new HashMap<>();
        list.forEach(m -> {
            if (m.path("code").asText().equals("kraft-white")) {
                whiteKraft.put(m.path("shape").asText(), m.path("name").asText());
            }
        });
        assertThat(whiteKraft).containsEntry("BAG", "Kraft trắng").containsEntry("BOX", "Bìa kraft trắng");
    }

    @Test
    @DisplayName("A code is taken once per shape, and a type takes only the material of its own shape")
    void aCodeBelongsToOneShape() throws Exception {
        String code = "shared-" + suffix;
        UUID paper = UUID.fromString(createMaterial("BAG", code, "Giấy thử " + suffix, "DARK", 201)
                .path("data").path("id").asText());
        JsonNode missing = api.call("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", "BOX_M" + suffix.toUpperCase(Locale.ROOT), "shape", "BOX", "name", "Hộp thử " + suffix,
                "materials", List.of(code))), 400);
        assertThat(missing.path("fieldErrors").get(0).path("message").asText())
                .isEqualTo("Print material " + code + " is for a BAG, not a BOX");

        UUID board = UUID.fromString(createMaterial("BOX", code, "Bìa thử " + suffix, "WHITE", 201)
                .path("data").path("id").asText());
        JsonNode taken = createMaterial("BOX", code, "Bìa thử khác " + suffix, "WHITE", 409);
        assertThat(PrintRuleApi.code(taken)).isEqualTo("PRINT_MATERIAL_CODE_TAKEN");
        assertThat(taken.path("fieldErrors").get(0).path("field").asText()).isEqualTo("code");

        String typeCode = "BOX_M" + suffix.toUpperCase(Locale.ROOT);
        JsonNode type = api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", typeCode, "shape", "BOX", "name", "Hộp thử " + suffix, "materials", List.of(code))), 201);
        assertThat(type.path("shape").asText()).isEqualTo("BOX");
        // Only the board is the box type's: the bag's paper of the same code is still free.
        assertThat(api.data("SALES_MANAGER", get("/api/v1/print-materials/" + board), 200).path("typeCodes"))
                .singleElement().satisfies(taking -> assertThat(taking.asText()).isEqualTo(typeCode));
        assertThat(api.data("SALES_MANAGER", get("/api/v1/print-materials/" + paper), 200).path("typeCodes"))
                .isEmpty();
    }

    @Test
    @DisplayName("A new material is taken by a type at once; a new base needs a reason; INACTIVE is refused newly")
    void materialLifecycle() throws Exception {
        String code = "test-" + suffix;
        JsonNode created = createCupMaterial(code, "DARK", 201).path("data");
        UUID id = UUID.fromString(created.path("id").asText());
        assertThat(created.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("templateCount").asLong()).isZero();
        assertThat(PrintRuleApi.code(createCupMaterial(code, "DARK", 409))).isEqualTo("PRINT_MATERIAL_CODE_TAKEN");
        assertThat(PrintRuleApi.code(createCupMaterial("Not A Code", "DARK", 400))).isEqualTo("PRINT_RULE_INVALID");

        // A cup type takes the new material with no release; a bag type cannot (wrong shape).
        String typeCode = "CUP_M" + suffix.toUpperCase(Locale.ROOT);
        JsonNode type = api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", typeCode, "shape", "CUP", "name", "Ly thử " + typeCode, "sortOrder", 900,
                "materials", List.of(code))), 201);
        assertThat(type.path("materials").get(0).asText()).isEqualTo(code);
        JsonNode wrongShape = api.call("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", "BAG_M" + suffix.toUpperCase(Locale.ROOT), "shape", "BAG", "name", "Túi thử " + suffix,
                "materials", List.of(code))), 400);
        assertThat(wrongShape.path("fieldErrors").get(0).path("field").asText()).isEqualTo("materials[0]");
        assertThat(api.data("SALES_MANAGER", get("/api/v1/print-materials/" + id), 200).path("typeCodes").get(0)
                .asText()).isEqualTo(typeCode);

        // A new base without a reason is refused; with one it is stored and leaves a MATERIAL history row.
        Map<String, Object> toWhite = new HashMap<>();
        toWhite.put("version", created.path("version").asLong());
        toWhite.put("tone", "WHITE");
        JsonNode noReason = api.call("SALES_MANAGER", api.body(put("/api/v1/print-materials/" + id), toWhite), 400);
        assertThat(noReason.path("fieldErrors").get(0).path("field").asText()).isEqualTo("note");
        toWhite.put("note", "Giấy này thực ra là nền trắng");
        toWhite.put("code", "ignored");
        JsonNode white = api.data("SALES_MANAGER", api.body(put("/api/v1/print-materials/" + id), toWhite), 200);
        assertThat(white.path("tone").asText()).isEqualTo("WHITE");
        assertThat(white.path("code").asText()).as("frozen").isEqualTo(code);
        JsonNode history = api.data("SALES_MANAGER",
                get("/api/v1/print-methods/changes").param("printMaterialId", id.toString()), 200).path("items");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).path("tier").asText()).isEqualTo("MATERIAL");
        assertThat(history.get(0).path("printMaterialCode").asText()).isEqualTo(code);
        assertThat(history.get(0).path("reason").asText()).isEqualTo("Giấy này thực ra là nền trắng");
        assertThat(history.get(0).path("after").path("tone").asText()).isEqualTo("WHITE");

        // INACTIVE: a type that already took it keeps it, a type newly taking it is refused.
        JsonNode off = api.data("SALES_MANAGER", api.body(post("/api/v1/print-materials/" + id + "/deactivation"),
                Map.of("version", white.path("version").asLong())), 200);
        assertThat(off.path("status").asText()).isEqualTo("INACTIVE");
        api.data("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + type.path("id").asText()), Map.of(
                "version", type.path("version").asLong(), "name", "Ly thử đổi " + typeCode)), 200);
        JsonNode refused = api.call("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", "CUP_N" + suffix.toUpperCase(Locale.ROOT), "shape", "CUP", "name", "Ly thử N" + suffix,
                "materials", List.of(code))), 400);
        assertThat(PrintRuleApi.code(refused)).isEqualTo("PRINT_RULE_INVALID");
    }

    @Test
    @DisplayName("Sales staff read the materials and cannot write them")
    void permissions() throws Exception {
        api.data("SALES_STAFF", get("/api/v1/print-materials"), 200);
        api.call("SALES_STAFF", api.body(post("/api/v1/print-materials"), Map.of("code", "x-" + suffix,
                "shape", "CUP", "name", "X " + suffix, "tone", "OTHER")), 403);
    }
}
