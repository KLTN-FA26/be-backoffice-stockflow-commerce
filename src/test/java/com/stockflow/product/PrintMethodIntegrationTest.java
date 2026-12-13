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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Print methods over HTTP (design-3d-print plan §3.5, tasks 1.2): the seeded grants of {@code product-print-methods},
 * create with a matrix, the one "Save" with the version read, a save that changes nothing, switching off, and the
 * history rows of every write sharing one change set. The method created here prints only on a bag type of its own
 * (with no material, so no template matches it), so it changes no other test's options.
 */
@SecuredIntegrationTest
class PrintMethodIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private PrintRuleApi api;
    private String suffix;
    private UUID ownType;

    @BeforeEach
    void aBagTypeOfItsOwn() throws Exception {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        api = new PrintRuleApi(mvc, decoder, json, user);
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        JsonNode type = api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of(
                "code", "BAG_T" + suffix, "shape", "BAG", "name", "Túi thử " + suffix, "sortOrder", 900,
                "materials", List.of())), 201);
        ownType = UUID.fromString(type.path("id").asText());
    }

    private Map<String, Object> newMethod() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "T" + suffix);
        body.put("name", "In thử " + suffix);
        body.put("inkMode", "SPOT");
        body.put("maxColours", 2);
        body.put("toneMode", "SOLID");
        body.put("minLineMm", 0.3);
        body.put("minTextPt", 7);
        body.put("minReverseLineMm", 0.4);
        body.put("minReverseTextPt", 9);
        body.put("sortOrder", 900);
        body.put("cells", List.of(Map.of("printProductTypeId", ownType.toString(), "printLayout", "ONE_SIDE",
                "safeTopMm", 0, "safeBottomMm", 0, "safeSideMm", 0, "bleedMm", 3)));
        body.put("note", "Máy mới");
        return body;
    }

    private JsonNode history(UUID methodId) throws Exception {
        return api.data("SALES_STAFF", get("/api/v1/print-methods/changes")
                .param("printMethodId", methodId.toString()).param("size", "50"), 200).path("items");
    }

    @Test
    @DisplayName("Sales read the seeded methods with their matrix and usage; only the Sales Manager writes")
    void readAndPermissions() throws Exception {
        JsonNode list = api.data("SALES_STAFF", get("/api/v1/print-methods").param("status", "ACTIVE"), 200);
        List<String> codes = new ArrayList<>();
        list.forEach(m -> codes.add(m.path("code").asText()));
        assertThat(codes).contains("SCREEN", "DRY_OFFSET", "OFFSET", "FLEXO");
        assertThat(codes.indexOf("SCREEN")).as("by sort order").isLessThan(codes.indexOf("FLEXO"));

        JsonNode screen = api.data("PRODUCTION_COORDINATOR",
                get("/api/v1/print-methods/" + PrintRuleApi.method("SCREEN")), 200);
        assertThat(screen.path("inkMode").asText()).isEqualTo("SPOT");
        assertThat(screen.path("maxColours").asInt()).isEqualTo(3);
        assertThat(screen.path("cells").size()).isPositive();
        JsonNode paperCup = null;
        for (JsonNode cell : screen.path("cells")) {
            if ("CUP_PAPER_WHITE".equals(cell.path("productTypeCode").asText())) {
                paperCup = cell;
            }
        }
        assertThat(paperCup).isNotNull();
        assertThat(paperCup.path("printLayout").asText()).isEqualTo("ONE_SIDE");
        assertThat(paperCup.path("frameWidthMm").decimalValue()).isEqualByComparingTo("60");
        assertThat(paperCup.path("effectiveMaxColours").asInt()).isEqualTo(3);
        assertThat(screen.path("usage").path("variants").asLong()).as("the demo cup offers it").isPositive();
        // Unknown (left out, as every null) while no module implements the count; a number once one does.
        for (String count : List.of("designs", "pendingReviews", "producers")) {
            JsonNode value = screen.path("usage").path(count);
            assertThat(value.isMissingNode() || value.canConvertToLong()).as(count).isTrue();
        }

        assertThat(PrintRuleApi.code(api.call("SALES_STAFF", api.body(post("/api/v1/print-methods"), newMethod()),
                403))).isNotBlank();
        api.call("WAREHOUSE_STAFF", get("/api/v1/print-methods"), 403);
        api.call("PRODUCTION_COORDINATOR", api.body(put("/api/v1/print-methods/" + PrintRuleApi.method("SCREEN")),
                Map.of("version", 0, "name", "x")), 403);
    }

    @Test
    @DisplayName("Create, save with the version read, a save that changes nothing, switch off: one change set each")
    void createSaveAndHistory() throws Exception {
        JsonNode created = api.data("SALES_MANAGER", api.body(post("/api/v1/print-methods"), newMethod()), 201);
        UUID id = UUID.fromString(created.path("id").asText());
        long version = created.path("version").asLong();
        assertThat(created.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("overLimitPolicy").asText()).as("default").isEqualTo("BLOCK");
        assertThat(created.path("whiteInk").asBoolean()).isFalse();
        assertThat(created.path("cells")).singleElement().satisfies(c -> {
            assertThat(c.path("productTypeCode").asText()).isEqualTo("BAG_T" + suffix);
            assertThat(c.path("bleedMm").decimalValue()).isEqualByComparingTo("3");
        });

        JsonNode createdRows = history(id);
        assertThat(createdRows).hasSize(2);
        assertThat(createdRows).allSatisfy(row -> {
            assertThat(row.path("action").asText()).isEqualTo("CREATE");
            assertThat(row.path("changeSetId").asText()).isEqualTo(createdRows.get(0).path("changeSetId").asText());
            assertThat(row.path("reason").asText()).isEqualTo("Máy mới");
            assertThat(row.path("changedByName").isMissingNode()).isFalse();
            assertThat(row.hasNonNull("before")).isFalse();
        });
        assertThat(createdRows).extracting(row -> row.path("tier").asText())
                .containsExactlyInAnyOrder("METHOD", "MATRIX_CELL");

        // A save of the name only: everything else, the matrix included, is kept.
        JsonNode renamed = api.data("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id),
                Map.of("version", version, "name", "In thử mới " + suffix)), 200);
        assertThat(renamed.path("name").asText()).isEqualTo("In thử mới " + suffix);
        assertThat(renamed.path("maxColours").asInt()).isEqualTo(2);
        assertThat(renamed.path("minLineMm").decimalValue()).isEqualByComparingTo("0.3");
        assertThat(renamed.path("cells")).hasSize(1);
        assertThat(renamed.path("version").asLong()).isGreaterThan(version);
        JsonNode update = history(id).get(0);
        assertThat(update.path("tier").asText()).isEqualTo("METHOD");
        assertThat(update.path("action").asText()).isEqualTo("UPDATE");
        assertThat(update.path("before").path("name").asText()).isEqualTo("In thử " + suffix);
        assertThat(update.path("after").path("name").asText()).isEqualTo("In thử mới " + suffix);

        // The version read before the rename is stale.
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id),
                Map.of("version", version, "maxColours", 1)), 409))).isEqualTo("OPTIMISTIC_LOCK");

        // The same values again: nothing written, the version stays.
        long current = renamed.path("version").asLong();
        JsonNode same = api.data("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id),
                Map.of("version", current, "name", "In thử mới " + suffix, "maxColours", 2)), 200);
        assertThat(same.path("version").asLong()).isEqualTo(current);
        assertThat(history(id)).hasSize(3);

        // cells sent empty: the matrix is replaced, the cell removed, its row in the same change set as nothing else.
        JsonNode emptied = api.data("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id),
                Map.of("version", current, "cells", List.of())), 200);
        assertThat(emptied.path("cells")).isEmpty();
        JsonNode removal = history(id).get(0);
        assertThat(removal.path("tier").asText()).isEqualTo("MATRIX_CELL");
        assertThat(removal.path("action").asText()).isEqualTo("DELETE");
        assertThat(removal.path("printProductTypeCode").asText()).isEqualTo("BAG_T" + suffix);
        assertThat(removal.path("printLayout").asText()).isEqualTo("ONE_SIDE");
        assertThat(removal.hasNonNull("after")).isFalse();

        JsonNode off = api.data("SALES_MANAGER", api.body(post("/api/v1/print-methods/" + id + "/deactivation"),
                Map.of("version", emptied.path("version").asLong(), "note", "Ngừng máy")), 200);
        assertThat(off.path("status").asText()).isEqualTo("INACTIVE");
        assertThat(history(id).get(0).path("after").path("status").asText()).isEqualTo("INACTIVE");
        JsonNode onlyInactive = api.data("SALES_STAFF", get("/api/v1/print-methods").param("status", "INACTIVE"),
                200);
        List<String> inactive = new ArrayList<>();
        onlyInactive.forEach(m -> inactive.add(m.path("code").asText()));
        assertThat(inactive).contains("T" + suffix).doesNotContain("SCREEN");

        assertThat(jdbc.queryForObject("SELECT count(DISTINCT change_set_id) FROM product.print_rule_changes "
                + "WHERE print_method_id = ?", Long.class, id)).isEqualTo(4);
    }

    @Test
    @DisplayName("A save whose numbers differ only in scale writes no history row (and no 500); a real change writes one")
    void scaleOnlyIsNoChange() throws Exception {
        JsonNode created = api.data("SALES_MANAGER", api.body(post("/api/v1/print-methods"), newMethod()), 201);
        UUID id = UUID.fromString(created.path("id").asText());
        long version = created.path("version").asLong();
        int rows = history(id).size();

        // 0.30 for 0.3 and 3.00 for 3: as jsonb the same, so ck_print_rule_changes_shape would refuse an UPDATE row.
        Map<String, Object> same = new LinkedHashMap<>();
        same.put("version", version);
        same.put("minLineMm", new java.math.BigDecimal("0.30"));
        same.put("cells", List.of(Map.of("printProductTypeId", ownType.toString(), "printLayout", "ONE_SIDE",
                "safeTopMm", new java.math.BigDecimal("0.00"), "safeBottomMm", 0, "safeSideMm", 0,
                "bleedMm", new java.math.BigDecimal("3.00"))));
        JsonNode unchanged = api.data("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id), same), 200);
        assertThat(unchanged.path("version").asLong()).isEqualTo(version);
        assertThat(history(id)).hasSize(rows);

        Map<String, Object> real = new LinkedHashMap<>(same);
        real.put("minLineMm", new java.math.BigDecimal("0.35"));
        real.put("cells", List.of(Map.of("printProductTypeId", ownType.toString(), "printLayout", "ONE_SIDE",
                "safeTopMm", 0, "safeBottomMm", 0, "safeSideMm", 0, "bleedMm", new java.math.BigDecimal("2.5"))));
        api.data("SALES_MANAGER", api.body(put("/api/v1/print-methods/" + id), real), 200);
        JsonNode after = history(id);
        assertThat(after).hasSize(rows + 2);
        assertThat(after.get(0).path("action").asText()).isEqualTo("UPDATE");
        assertThat(after.get(1).path("action").asText()).isEqualTo("UPDATE");
        assertThat(after).extracting(r -> r.path("tier").asText()).contains("METHOD", "MATRIX_CELL");
    }

    @Test
    @DisplayName("Refusals carry their code and field: a code taken, an unknown enum, a cell's impossible geometry")
    void refusals() throws Exception {
        Map<String, Object> duplicate = newMethod();
        duplicate.put("code", "SCREEN");
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(post("/api/v1/print-methods"), duplicate),
                409))).isEqualTo("PRINT_METHOD_CODE_TAKEN");

        Map<String, Object> sameName = newMethod();
        sameName.put("name", "In lụa");
        JsonNode nameTaken = api.call("SALES_MANAGER", api.body(post("/api/v1/print-methods"), sameName), 409);
        assertThat(PrintRuleApi.code(nameTaken)).isEqualTo("PRINT_METHOD_NAME_TAKEN");

        Map<String, Object> unknownInk = newMethod();
        unknownInk.put("inkMode", "GLITTER");
        JsonNode badInk = api.call("SALES_MANAGER", api.body(post("/api/v1/print-methods"), unknownInk), 400);
        assertThat(PrintRuleApi.code(badInk)).isEqualTo("PRINT_RULE_INVALID");
        assertThat(badInk.path("fieldErrors").get(0).path("field").asText()).isEqualTo("inkMode");

        Map<String, Object> framedBag = newMethod();
        framedBag.put("cells", List.of(Map.of("printProductTypeId", ownType.toString(), "printLayout", "ONE_SIDE",
                "frameWidthMm", 60, "safeTopMm", 0, "safeBottomMm", 0, "safeSideMm", 0, "bleedMm", 3)));
        JsonNode badCell = api.call("SALES_MANAGER", api.body(post("/api/v1/print-methods"), framedBag), 400);
        assertThat(PrintRuleApi.code(badCell)).isEqualTo("PRINT_RULE_INVALID");
        assertThat(badCell.path("fieldErrors").get(0).path("field").asText()).startsWith("cells[0].");

        Map<String, Object> noType = newMethod();
        noType.put("cells", List.of(Map.of("printProductTypeId", UUID.randomUUID().toString(),
                "printLayout", "ONE_SIDE")));
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(post("/api/v1/print-methods"), noType),
                404))).isEqualTo("PRINT_PRODUCT_TYPE_NOT_FOUND");

        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", get("/api/v1/print-methods/" + UUID.randomUUID()),
                404))).isEqualTo("PRINT_METHOD_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.print_methods WHERE code = ?", Long.class,
                "T" + suffix)).as("nothing of a refused create was written").isZero();
    }

    @Test
    @DisplayName("Impact preview: the PUT body's effect on the demo cup's options - lost, changed - and nothing written")
    void impactPreviewWritesNothing() throws Exception {
        UUID screen = PrintRuleApi.method("SCREEN");
        JsonNode before = api.data("SALES_MANAGER", get("/api/v1/print-methods/" + screen), 200);
        long version = before.path("version").asLong();
        String path = "/api/v1/print-methods/" + screen + "/impact";

        // Every cell removed: the demo cup no longer offers screen printing.
        JsonNode emptied = api.data("SALES_MANAGER", api.body(post(path), Map.of("version", version,
                "cells", List.of())), 200);
        assertThat(emptied.path("methodId").asText()).isEqualTo(screen.toString());
        assertThat(emptied.path("templatesLosing").asInt()).isPositive();
        assertThat(emptied.path("variantsLosing").asInt()).isPositive();
        assertThat(emptied.path("templates")).anySatisfy(t -> {
            assertThat(t.path("templateId").asText()).isEqualTo(PrintRuleApi.DEMO_TEMPLATE.toString());
            assertThat(t.path("lost")).extracting(JsonNode::asText).contains("ONE_SIDE");
        });
        JsonNode pending = emptied.path("pendingReviews");
        assertThat(pending.isMissingNode() || pending.canConvertToLong()).as("null until design counts").isTrue();

        // One colour fewer for the method: the same options, under another rule.
        JsonNode fewer = api.data("SALES_MANAGER", api.body(post(path), Map.of("version", version,
                "maxColours", before.path("maxColours").asInt() - 1)), 200);
        assertThat(fewer.path("templatesLosing").asInt()).isZero();
        assertThat(fewer.path("templatesChanging").asInt()).isPositive();

        // Nothing changed: nothing affected.
        JsonNode same = api.data("SALES_MANAGER", api.body(post(path), Map.of("version", version)), 200);
        assertThat(same.path("templates")).isEmpty();
        assertThat(same.path("templatesChanging").asInt()).isZero();

        JsonNode after = api.data("SALES_MANAGER", get("/api/v1/print-methods/" + screen), 200);
        assertThat(after.path("version").asLong()).as("a preview writes nothing").isEqualTo(version);
        assertThat(after.path("maxColours").asInt()).isEqualTo(before.path("maxColours").asInt());
        assertThat(after.path("cells").size()).isEqualTo(before.path("cells").size());

        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(post(path), Map.of("version", version + 7)),
                409))).isEqualTo("OPTIMISTIC_LOCK");
        api.call("SALES_STAFF", api.body(post(path), Map.of("version", version)), 403);
    }
}
