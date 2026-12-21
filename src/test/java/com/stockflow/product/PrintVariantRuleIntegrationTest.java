package com.stockflow.product;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.catalog.internal.service.CatalogCustomizationService;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.internal.domain.PrintRuleFingerprint;
import com.stockflow.support.DemoData;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.stockflow.product.PrintRuleApi.DEMO_TEMPLATE;
import static com.stockflow.product.PrintRuleApi.DEMO_VARIANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The effective rule against the seed and the demo cup (tasks 1.4, 1.5): {@code product :: api PrintMethods}, the
 * storefront's {@code printOptions}, "look a variant up", and a variant exception written, changed and removed with
 * its history. Every exception written here is removed before the test ends.
 */
@SecuredIntegrationTest
class PrintVariantRuleIntegrationTest {

    /** The seed's methods: other tests may add their own, never on a paper cup. */
    private static final Set<String> SEEDED = Set.of("SCREEN", "DRY_OFFSET", "OFFSET", "FLEXO");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PrintMethods printMethods;
    @Autowired CatalogCustomizationService catalog;

    private PrintRuleApi api;

    @BeforeEach
    void setUp() {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        api = new PrintRuleApi(mvc, decoder, json, user);
    }

    private List<PrintOption> seededOptions() {
        return printMethods.optionsOf(DEMO_TEMPLATE).stream().filter(o -> SEEDED.contains(o.methodCode())).toList();
    }

    @Test
    @DisplayName("The demo paper cup offers SCREEN one side, OFFSET and FLEXO full wrap, as the seed's matrix says")
    void resolvesTheSeed() {
        List<PrintOption> options = seededOptions();
        assertThat(options).extracting(PrintOption::methodCode, PrintOption::printLayout).containsExactly(
                tuple("SCREEN", "ONE_SIDE"), tuple("OFFSET", "FULL_WRAP"), tuple("FLEXO", "FULL_WRAP"));
        PrintOption screen = options.get(0);
        assertThat(screen.productTypeCode()).isEqualTo("CUP_PAPER_WHITE");
        assertThat(screen.maxColours()).isEqualTo(3);
        assertThat(screen.frameWidthMm()).isEqualByComparingTo("60");
        assertThat(screen.safeTopMm()).isEqualByComparingTo("3");
        // No bleed for a screen print (V20270421000200: set on the admin screen 2026-12-17, kept as the starting data).
        assertThat(screen.bleedMm()).isEqualByComparingTo("0");
        assertThat(screen.fingerprint()).isEqualTo(PrintRuleFingerprint.of(screen));
        PrintOption offset = options.get(1);
        assertThat(offset.seamMode()).isEqualTo("GLUE");
        assertThat(offset.seamGapMm()).isEqualByComparingTo("13");
        assertThat(offset.inkMode()).isEqualTo("PROCESS_SPOT");

        assertThat(printMethods.option(DEMO_TEMPLATE, "SCREEN", "ONE_SIDE")).get()
                .extracting(PrintOption::fingerprint).isEqualTo(screen.fingerprint());
        assertThat(printMethods.option(DEMO_TEMPLATE, "SCREEN", "FULL_WRAP")).isEmpty();
        assertThat(printMethods.option(DEMO_TEMPLATE, "DRY_OFFSET", "ONE_SIDE")).as("bags only").isEmpty();
        assertThat(printMethods.optionsOf(List.of(DEMO_TEMPLATE, UUID.randomUUID())))
                .hasSize(2).allSatisfy((id, list) -> assertThat(list).isNotNull());
        assertThat(printMethods.methodByCode("DRY_OFFSET")).get().satisfies(m -> {
            assertThat(m.id()).isEqualTo(PrintRuleApi.method("DRY_OFFSET"));
            assertThat(m.active()).isTrue();
        });
        assertThat(printMethods.methodByCode("NO_SUCH")).isEmpty();
        assertThat(printMethods.methodByCode("SCREEN").map(PrintMethodSummary::sortOrder)).contains(10);
    }

    @Test
    @DisplayName("The storefront's studio reads the same options with each template")
    void storefrontReadsPrintOptions() {
        var customization = catalog.variantCustomization(DemoData.PRODUCT_CUP, DemoData.BLANK_CUP, "Ly giấy");
        assertThat(customization.templates()).anySatisfy(t -> {
            assertThat(t.config().templateId()).isEqualTo(DEMO_TEMPLATE);
            assertThat(t.printOptions()).filteredOn(o -> SEEDED.contains(o.methodCode()))
                    .extracting(PrintOption::fingerprint)
                    .containsExactlyElementsOf(seededOptions().stream().map(PrintOption::fingerprint).toList());
        });
    }

    @Test
    @DisplayName("Look a variant up: options with sources per field, by variant id or SKU; an unknown one is 404")
    void effectiveLookup() throws Exception {
        JsonNode bySku = api.data("PRODUCTION_COORDINATOR", get("/api/v1/print-methods/effective")
                .param("sku", "LY-GIAY-DEMO-12OZ"), 200);
        assertThat(bySku.path("variantId").asText()).isEqualTo(DEMO_VARIANT.toString());
        JsonNode template = bySku.path("templates").get(0);
        assertThat(template.path("templateId").asText()).isEqualTo(DEMO_TEMPLATE.toString());
        assertThat(template.path("shape").asText()).isEqualTo("CUP");
        assertThat(template.path("material").asText()).isEqualTo("paper-white");
        assertThat(template.path("typeSource").asText()).isEqualTo("AUTOMATIC");
        JsonNode screen = null;
        for (JsonNode o : template.path("options")) {
            if ("SCREEN".equals(o.path("methodCode").asText())) {
                screen = o;
            }
        }
        assertThat(screen).isNotNull();
        assertThat(screen.path("sources").path("frameWidthMm").asText()).isEqualTo("MATRIX");
        assertThat(screen.path("sources").path("maxColours").asText()).isEqualTo("METHOD");
        assertThat(screen.path("fingerprint").asText()).matches("[0-9a-f]{64}");
        assertThat(template.path("incomplete")).isEmpty();

        assertThat(PrintRuleApi.code(api.call("SALES_STAFF", get("/api/v1/print-methods/effective")
                .param("variantId", UUID.randomUUID().toString()), 404))).isEqualTo("VARIANT_NOT_FOUND");
        assertThat(PrintRuleApi.code(api.call("SALES_STAFF", get("/api/v1/print-methods/effective"), 400)))
                .isEqualTo("PRINT_RULE_INVALID");
    }

    @Test
    @DisplayName("An exception switches SCREEN off for the demo cup, then on with 2 colours, then goes; history follows")
    void exceptionLifecycle() throws Exception {
        UUID screen = PrintRuleApi.method("SCREEN");
        String fingerprintBefore = printMethods.option(DEMO_TEMPLATE, "SCREEN", "ONE_SIDE").orElseThrow()
                .fingerprint();
        Map<String, Object> off = new HashMap<>(Map.of("variantId", DEMO_VARIANT.toString(),
                "printMethodId", screen.toString(), "printLayout", "ONE_SIDE", "allowed", false));

        JsonNode noReason = api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), off), 400);
        assertThat(PrintRuleApi.code(noReason)).isEqualTo("PRINT_RULE_INVALID");
        assertThat(noReason.path("fieldErrors").get(0).path("field").asText()).isEqualTo("reason");

        off.put("reason", "Khách không in lụa");
        UUID ruleId = null;
        try {
            JsonNode written = api.data("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), off), 200);
            ruleId = UUID.fromString(written.path("id").asText());
            assertThat(written.path("allowed").asBoolean()).isFalse();
            assertThat(written.path("methodCode").asText()).isEqualTo("SCREEN");
            assertThat(written.path("sku").asText()).isEqualTo("LY-GIAY-DEMO-12OZ");
            assertThat(printMethods.option(DEMO_TEMPLATE, "SCREEN", "ONE_SIDE")).isEmpty();

            // Written again as if new: someone else's exception is there.
            assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"),
                    off), 409))).isEqualTo("OPTIMISTIC_LOCK");

            Map<String, Object> twoColours = new HashMap<>(off);
            twoColours.put("allowed", true);
            twoColours.put("maxColours", 2);
            twoColours.put("reason", "Máy hai màu");
            twoColours.put("version", written.path("version").asLong());
            JsonNode changed = api.data("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), twoColours),
                    200);
            assertThat(changed.path("maxColours").asInt()).isEqualTo(2);
            PrintOption option = printMethods.option(DEMO_TEMPLATE, "SCREEN", "ONE_SIDE").orElseThrow();
            assertThat(option.maxColours()).isEqualTo(2);
            assertThat(option.sources()).containsEntry("maxColours", "EXCEPTION").containsEntry("allowed",
                    "EXCEPTION");
            assertThat(option.fingerprint()).isNotEqualTo(fingerprintBefore);

            JsonNode listed = api.data("SALES_STAFF", get("/api/v1/print-variant-rules")
                    .param("variantId", DEMO_VARIANT.toString()), 200);
            assertThat(listed).singleElement().satisfies(r -> assertThat(r.path("reason").asText())
                    .isEqualTo("Máy hai màu"));
            assertThat(api.data("SALES_STAFF", get("/api/v1/print-variant-rules")
                    .param("printMethodId", screen.toString()), 200))
                    .anySatisfy(r -> assertThat(r.path("id").asText()).isEqualTo(written.path("id").asText()));

            api.call("SALES_STAFF", delete("/api/v1/print-variant-rules/" + ruleId)
                    .param("version", changed.path("version").asText()), 403);
            assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", delete("/api/v1/print-variant-rules/" + ruleId)
                    .param("version", written.path("version").asText()), 409))).isEqualTo("OPTIMISTIC_LOCK");
            api.call("SALES_MANAGER", delete("/api/v1/print-variant-rules/" + ruleId)
                    .param("version", changed.path("version").asText()).param("note", "Thôi"), 204);
            ruleId = null;
            assertThat(printMethods.option(DEMO_TEMPLATE, "SCREEN", "ONE_SIDE")).get()
                    .extracting(PrintOption::fingerprint).isEqualTo(fingerprintBefore);

            JsonNode rows = api.data("SALES_STAFF", get("/api/v1/print-methods/changes")
                    .param("variantId", DEMO_VARIANT.toString()).param("tier", "VARIANT_RULE")
                    .param("printMethodId", screen.toString()), 200).path("items");
            assertThat(rows).extracting(r -> r.path("action").asText()).startsWith("DELETE", "UPDATE", "CREATE");
            assertThat(rows.get(1).path("before").path("allowed").asBoolean()).isFalse();
            assertThat(rows.get(1).path("after").path("maxColours").asInt()).isEqualTo(2);
            assertThat(rows.get(0).path("reason").asText()).isEqualTo("Thôi");
        } finally {
            if (ruleId != null) {
                jdbc.update("DELETE FROM product.print_variant_rules WHERE id = ?", ruleId);
            }
        }
    }

    @Test
    @DisplayName("No exception on an INACTIVE method, an unknown variant or method")
    void refusals() throws Exception {
        String code = "TX" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT);
        JsonNode method = api.data("SALES_MANAGER", api.body(post("/api/v1/print-methods"), Map.of("code", code,
                "name", "In thử " + code, "inkMode", "SPOT", "maxColours", 1, "toneMode", "SOLID", "minLineMm", 0.3,
                "minTextPt", 7, "minReverseLineMm", 0.4, "minReverseTextPt", 9)), 201);
        api.data("SALES_MANAGER", api.body(post("/api/v1/print-methods/" + method.path("id").asText()
                + "/deactivation"), Map.of("version", method.path("version").asLong())), 200);

        Map<String, Object> rule = new HashMap<>(Map.of("variantId", DEMO_VARIANT.toString(),
                "printMethodId", method.path("id").asText(), "printLayout", "ONE_SIDE", "allowed", false,
                "reason", "Thử"));
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), rule),
                409))).isEqualTo("PRINT_METHOD_INACTIVE");
        rule.put("printMethodId", UUID.randomUUID().toString());
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), rule),
                404))).isEqualTo("PRINT_METHOD_NOT_FOUND");
        rule.put("variantId", UUID.randomUUID().toString());
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", api.body(put("/api/v1/print-variant-rules"), rule),
                404))).isEqualTo("VARIANT_NOT_FOUND");
        assertThat(PrintRuleApi.code(api.call("SALES_MANAGER", delete("/api/v1/print-variant-rules/"
                + UUID.randomUUID()).param("version", "0"), 404))).isEqualTo("PRINT_VARIANT_RULE_NOT_FOUND");
    }
}
