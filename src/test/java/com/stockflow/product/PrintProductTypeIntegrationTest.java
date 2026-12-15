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

import static com.stockflow.product.PrintRuleApi.DEMO_VARIANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Print product types and a variant put in one by hand (design-3d-print plan §3.2, §3.5, task 1.3): one ACTIVE type
 * per (shape, material), code and shape frozen, the automatic match of the demo cup and its manual override, checked
 * against the variant's template shapes, and the history rows. The demo cup goes back to the automatic match before
 * each test ends.
 */
@SecuredIntegrationTest
class PrintProductTypeIntegrationTest {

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
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private JsonNode createCupType(String code, List<String> materials, int status) throws Exception {
        return api.call("SALES_MANAGER", api.body(post("/api/v1/print-product-types"), Map.of("code", code,
                "shape", "CUP", "name", "Ly thử " + code, "sortOrder", 900, "materials", materials)), status);
    }

    private static boolean absent(JsonNode data) {
        return data.isNull() || data.isMissingNode();
    }

    @Test
    @DisplayName("Create, a material another ACTIVE type takes, edit keeping what is left out, switch off and on")
    void typeLifecycle() throws Exception {
        JsonNode created = createCupType("CUP_T" + suffix, List.of(), 201).path("data");
        UUID id = UUID.fromString(created.path("id").asText());
        assertThat(created.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("shape").asText()).isEqualTo("CUP");
        assertThat(created.path("variantCount").asLong()).isZero();

        JsonNode clash = createCupType("CUP_U" + suffix, List.of("paper-white"), 409);
        assertThat(PrintRuleApi.code(clash)).as("the seed's paper cup takes it")
                .isEqualTo("PRINT_PRODUCT_TYPE_MATERIAL_TAKEN");
        assertThat(clash.path("fieldErrors").get(0).path("field").asText()).isEqualTo("materials[0]");
        assertThat(PrintRuleApi.code(createCupType("CUP_T" + suffix, List.of(), 409)))
                .isEqualTo("PRINT_PRODUCT_TYPE_CODE_TAKEN");
        JsonNode unknown = createCupType("CUP_X" + suffix, List.of("glass"), 400);
        assertThat(PrintRuleApi.code(unknown)).isEqualTo("PRINT_RULE_INVALID");

        Map<String, Object> rename = new HashMap<>();
        rename.put("version", created.path("version").asLong());
        rename.put("name", "Ly thử mới " + suffix);
        rename.put("code", "IGNORED");
        rename.put("shape", "BAG");
        JsonNode renamed = api.data("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + id), rename),
                200);
        assertThat(renamed.path("name").asText()).isEqualTo("Ly thử mới " + suffix);
        assertThat(renamed.path("code").asText()).as("frozen").isEqualTo("CUP_T" + suffix);
        assertThat(renamed.path("shape").asText()).as("frozen").isEqualTo("CUP");
        assertThat(renamed.path("sortOrder").asInt()).as("kept").isEqualTo(900);

        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + id),
                Map.of("version", created.path("version").asLong(), "sortOrder", 1)), 409)))
                .isEqualTo("OPTIMISTIC_LOCK");
        JsonNode taken = api.call("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + id),
                Map.of("version", renamed.path("version").asLong(), "materials", List.of("kraft"))), 409);
        assertThat(PrintRuleApi.code(taken)).isEqualTo("PRINT_PRODUCT_TYPE_MATERIAL_TAKEN");

        JsonNode off = api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types/" + id
                + "/deactivation"), Map.of("version", renamed.path("version").asLong())), 200);
        assertThat(off.path("status").asText()).isEqualTo("INACTIVE");
        // Switched off, a type may list a material an ACTIVE type takes; switching it on again is then refused.
        JsonNode withKraft = api.data("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + id),
                Map.of("version", off.path("version").asLong(), "materials", List.of("kraft"))), 200);
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(post("/api/v1/print-product-types/" + id
                + "/activation"), Map.of("version", withKraft.path("version").asLong())), 409)))
                .isEqualTo("PRINT_PRODUCT_TYPE_MATERIAL_TAKEN");
        JsonNode without = api.data("SALES_MANAGER", api.body(put("/api/v1/print-product-types/" + id),
                Map.of("version", withKraft.path("version").asLong(), "materials", List.of())), 200);
        JsonNode on = api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types/" + id + "/activation"),
                Map.of("version", without.path("version").asLong())), 200);
        assertThat(on.path("status").asText()).isEqualTo("ACTIVE");

        JsonNode rows = api.data("SALES_STAFF", get("/api/v1/print-methods/changes")
                .param("printProductTypeId", id.toString()).param("tier", "PRODUCT_TYPE"), 200).path("items");
        assertThat(rows).extracting(r -> r.path("action").asText())
                .containsExactly("UPDATE", "UPDATE", "UPDATE", "UPDATE", "UPDATE", "CREATE");
        assertThat(rows.get(2).path("after").path("materials")).extracting(JsonNode::asText).containsExactly("kraft");
        api.call("SALES_STAFF", api.body(post("/api/v1/print-product-types"), Map.of("code", "X")), 403);
    }

    @Test
    @DisplayName("The demo cup matches CUP_PAPER_WHITE; put by hand in CUP_KRAFT it offers kraft's options; back again")
    void manualOverride() throws Exception {
        UUID paperCup = PrintRuleApi.type("CUP_PAPER_WHITE");
        UUID kraft = PrintRuleApi.type("CUP_KRAFT");
        assertThat(absent(api.data("SALES_STAFF", get("/api/v1/print-variant-types/" + DEMO_VARIANT), 200)))
                .as("no manual choice in the seed").isTrue();
        JsonNode members = api.data("SALES_STAFF", get("/api/v1/print-product-types/" + paperCup + "/variants"),
                200);
        assertThat(members).anySatisfy(m -> {
            assertThat(m.path("variantId").asText()).isEqualTo(DEMO_VARIANT.toString());
            assertThat(m.path("source").asText()).isEqualTo("AUTOMATIC");
            assertThat(m.path("templates")).isNotEmpty();
        });

        try {
            JsonNode chosen = api.data("SALES_MANAGER", api.body(put("/api/v1/print-variant-types/" + DEMO_VARIANT),
                    Map.of("printProductTypeId", kraft.toString(), "note", "Khách đổi sang giấy kraft")), 200);
            assertThat(chosen.path("productTypeCode").asText()).isEqualTo("CUP_KRAFT");
            long version = chosen.path("version").asLong();

            JsonNode effective = api.data("SALES_STAFF", get("/api/v1/print-methods/effective")
                    .param("variantId", DEMO_VARIANT.toString()), 200);
            JsonNode template = effective.path("templates").get(0);
            assertThat(template.path("productTypeCode").asText()).isEqualTo("CUP_KRAFT");
            assertThat(template.path("typeSource").asText()).isEqualTo("MANUAL");
            assertThat(template.path("options")).isNotEmpty()
                    .allSatisfy(o -> assertThat(o.path("productTypeCode").asText()).isEqualTo("CUP_KRAFT"));
            JsonNode kraftMembers = api.data("SALES_STAFF", get("/api/v1/print-product-types/" + kraft
                    + "/variants"), 200);
            assertThat(kraftMembers).anySatisfy(m -> {
                assertThat(m.path("variantId").asText()).isEqualTo(DEMO_VARIANT.toString());
                assertThat(m.path("source").asText()).isEqualTo("MANUAL");
            });

            // A bag type does not fit a cup template; a first choice that is not first is stale.
            JsonNode wrongShape = api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-types/"
                    + DEMO_VARIANT), Map.of("printProductTypeId", PrintRuleApi.type("BAG_KRAFT_BROWN").toString(),
                    "version", version)), 400);
            assertThat(PrintRuleApi.code(wrongShape)).isEqualTo("PRINT_RULE_INVALID");
            assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-types/"
                    + DEMO_VARIANT), Map.of("printProductTypeId", paperCup.toString())), 409)))
                    .isEqualTo("OPTIMISTIC_LOCK");

            // An INACTIVE type is not chosen.
            JsonNode inactive = createCupType("CUP_I" + suffix, List.of(), 201).path("data");
            api.data("SALES_MANAGER", api.body(post("/api/v1/print-product-types/" + inactive.path("id").asText()
                    + "/deactivation"), Map.of("version", inactive.path("version").asLong())), 200);
            assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-types/"
                    + DEMO_VARIANT), Map.of("printProductTypeId", inactive.path("id").asText(), "version",
                    version)), 409))).isEqualTo("PRINT_PRODUCT_TYPE_INACTIVE");

            api.call("SALES_MANAGER", delete("/api/v1/print-variant-types/" + DEMO_VARIANT)
                    .param("version", Long.toString(version)).param("note", "Về tự động"), 204);
            JsonNode rows = api.data("SALES_STAFF", get("/api/v1/print-methods/changes")
                    .param("variantId", DEMO_VARIANT.toString()).param("tier", "VARIANT_TYPE"), 200)
                    .path("items");
            assertThat(rows.get(0).path("action").asText()).isEqualTo("DELETE");
            assertThat(rows.get(0).path("variantSku").asText()).isEqualTo("LY-GIAY-DEMO-12OZ");
            assertThat(rows.get(1).path("action").asText()).isEqualTo("CREATE");
            assertThat(rows.get(1).path("after").path("printProductTypeId").asText()).isEqualTo(kraft.toString());
        } finally {
            JsonNode left = api.data("SALES_STAFF", get("/api/v1/print-variant-types/" + DEMO_VARIANT), 200);
            if (!absent(left)) {
                api.call("SALES_MANAGER", delete("/api/v1/print-variant-types/" + DEMO_VARIANT)
                        .param("version", left.path("version").asText()), 204);
            }
        }
        JsonNode back = api.data("SALES_STAFF", get("/api/v1/print-methods/effective")
                .param("sku", "LY-GIAY-DEMO-12OZ"), 200).path("templates").get(0);
        assertThat(back.path("productTypeCode").asText()).isEqualTo("CUP_PAPER_WHITE");
        assertThat(back.path("typeSource").asText()).isEqualTo("AUTOMATIC");
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", delete("/api/v1/print-variant-types/" + DEMO_VARIANT)
                .param("version", "0"), 404))).isEqualTo("PRINT_VARIANT_TYPE_NOT_FOUND");
    }

    @Test
    @DisplayName("Templates matching no ACTIVE type are listed with why; the demo cup is not among them")
    void unmatched() throws Exception {
        JsonNode list = api.data("SALES_STAFF", get("/api/v1/print-product-types/unmatched"), 200);
        assertThat(list).allSatisfy(t -> assertThat(t.path("problem").asText()).isIn("NO_MODEL",
                "MANUAL_TYPE_INACTIVE", "MANUAL_TYPE_OTHER_SHAPE", "NO_ACTIVE_TYPE"));
        assertThat(list).noneSatisfy(t -> assertThat(t.path("variantId").asText())
                .isEqualTo(DEMO_VARIANT.toString()));

        JsonNode types = api.data("SALES_STAFF", get("/api/v1/print-product-types"), 200);
        assertThat(types).anySatisfy(t -> {
            assertThat(t.path("code").asText()).isEqualTo("CUP_PAPER_WHITE");
            assertThat(t.path("variantCount").asLong()).isPositive();
            assertThat(t.path("materials")).extracting(JsonNode::asText).contains("paper-white");
        });
    }
}
