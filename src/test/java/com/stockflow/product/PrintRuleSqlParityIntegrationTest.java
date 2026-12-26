package com.stockflow.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.internal.domain.PrintRuleFingerprint;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL twins of the print rule (V20270411000100) against the Java ones (task 1.5): {@code
 * product.print_rule_fingerprint(jsonb)} must hash exactly what {@link PrintRuleFingerprint} hashes, and {@code
 * product.effective_print_rule} - which the demo backfill, the seeds and the adversarial SQL freeze into snapshots -
 * must offer exactly the options {@link PrintMethods} offers, with the same values. A snapshot frozen by one and a file
 * fingerprinted by the other then compare equal.
 */
@SecuredIntegrationTest
class PrintRuleSqlParityIntegrationTest {

    private static final String EXAMPLE = "print-rule/1|SCREEN|ONE_SIDE|SPOT|3|true|true|true|SOLID|0.35|8.00|0.50|"
            + "10.00|true|BLOCK|FLAT_DEVELOPED|60.00|-|-|-|3.00|3.00|3.00|3.00";

    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired PrintMethods printMethods;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private String sqlFingerprint(PrintOption option) throws Exception {
        return jdbc.queryForObject("SELECT product.print_rule_fingerprint(CAST(? AS jsonb))", String.class,
                json.writeValueAsString(rule(option)));
    }

    /** The option as the snapshot's JSON names its values (ck_design_snapshot_print_rule). */
    private static Map<String, Object> rule(PrintOption o) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("methodCode", o.methodCode());
        rule.put("printLayout", o.printLayout());
        rule.put("inkMode", o.inkMode());
        rule.put("maxColours", o.maxColours());
        rule.put("whiteInk", o.whiteInk());
        rule.put("whiteCounts", o.whiteCounts());
        rule.put("whiteUnderbase", o.whiteUnderbase());
        rule.put("toneMode", o.toneMode());
        rule.put("minLineMm", o.minLineMm());
        rule.put("minTextPt", o.minTextPt());
        rule.put("minReverseLineMm", o.minReverseLineMm());
        rule.put("minReverseTextPt", o.minReverseTextPt());
        rule.put("specialInks", o.specialInks());
        rule.put("overLimitPolicy", o.overLimitPolicy());
        rule.put("taperedCupArtwork", o.taperedCupArtwork());
        rule.put("frameWidthMm", o.frameWidthMm());
        rule.put("frameHeightMm", o.frameHeightMm());
        rule.put("seamMode", o.seamMode());
        rule.put("seamGapMm", o.seamGapMm());
        rule.put("safeTopMm", o.safeTopMm());
        rule.put("safeBottomMm", o.safeBottomMm());
        rule.put("safeSideMm", o.safeSideMm());
        rule.put("bleedMm", o.bleedMm());
        return rule;
    }

    private static PrintOption option(String method, String layout, int maxColours, boolean white, String seamMode,
                                      BigDecimal seamGap, BigDecimal frameWidth, BigDecimal frameHeight,
                                      BigDecimal minLine, BigDecimal margin) {
        return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), method, "Tên", null, layout, "SPOT", maxColours,
                white, white, white, "SOLID", minLine, new BigDecimal("8.00"), new BigDecimal("0.50"),
                new BigDecimal("10.00"), false, "REVIEW", "RECT_MEDIAN", frameWidth, frameHeight, seamMode, seamGap,
                margin, margin, margin, margin, null, null, null, Map.of(), null);
    }

    @Test
    @DisplayName("The fingerprint of the plan's example is the same in SQL and in Java")
    void theExample() throws Exception {
        PrintOption screen = new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "In lụa", null,
                "ONE_SIDE", "SPOT", 3, true, true, true, "SOLID", new BigDecimal("0.35"), new BigDecimal("8.00"),
                new BigDecimal("0.50"), new BigDecimal("10.00"), true, "BLOCK", "FLAT_DEVELOPED",
                new BigDecimal("60.00"), null, null, null, new BigDecimal("3.00"), new BigDecimal("3.00"),
                new BigDecimal("3.00"), new BigDecimal("3.00"), null, null, null, Map.of(), null);
        assertThat(PrintRuleFingerprint.canonical(screen)).isEqualTo(EXAMPLE);
        String expected = jdbc.queryForObject("SELECT encode(sha256(convert_to(?, 'UTF8')), 'hex')", String.class,
                EXAMPLE);
        assertThat(PrintRuleFingerprint.of(screen)).isEqualTo(expected);
        assertThat(sqlFingerprint(screen)).isEqualTo(expected);
    }

    @Test
    @DisplayName("Hand-built rules - absent values, a seam, a frame height, rounding to two places - hash the same")
    void handBuiltRules() throws Exception {
        List<PrintOption> rules = List.of(
                option("FLEXO", "FULL_WRAP", 6, false, "GAP", new BigDecimal("2.5"), null, null,
                        new BigDecimal("0.2"), BigDecimal.ZERO),
                option("SCREEN", "TWO_SIDES", 1, false, null, null, new BigDecimal("55"), new BigDecimal("70.25"),
                        new BigDecimal("0.35"), new BigDecimal("1.5")),
                option("OFFSET", "ONE_SIDE", 12, true, null, null, new BigDecimal("80.005"), null,
                        new BigDecimal("0.125"), new BigDecimal("2.994")),
                option("DRY_OFFSET", "FULL_WRAP", 4, true, "OVERLAP", new BigDecimal("0"), null,
                        new BigDecimal("99.99"), null, null));
        for (PrintOption rule : rules) {
            assertThat(sqlFingerprint(rule)).as(PrintRuleFingerprint.canonical(rule))
                    .isEqualTo(PrintRuleFingerprint.of(rule));
        }
    }

    @Test
    @DisplayName("Every template offers the same options in SQL and in Java, with the same fingerprints and values")
    void theResolversAgree() throws Exception {
        List<UUID> templates = jdbc.queryForList("SELECT id FROM product.customization_templates", UUID.class);
        assertThat(templates).isNotEmpty();
        assertThat(agreeOn(templates)).as("options compared").isPositive();
    }

    @Test
    @DisplayName("A box and a bag of the same material code are of their own types in both, a box with five options")
    void theResolversAgreeOnABoxAndABagOfOneMaterialCode() throws Exception {
        UUID box = template("{\"kind\": \"parametric-box\", \"widthMm\": 200, \"depthMm\": 150, \"heightMm\": 80, "
                + "\"material\": \"kraft-white\"}");
        UUID bag = template("{\"kind\": \"parametric-bag\", \"widthMm\": 200, \"gussetMm\": 150, \"heightMm\": 80, "
                + "\"topFoldMm\": 0, \"bottomMarginMm\": 0, \"material\": \"kraft-white\"}");
        assertThat(printMethods.optionsOf(box)).hasSize(5)
                .allSatisfy(option -> assertThat(option.productTypeCode()).isEqualTo("BOX_KRAFT_WHITE"));
        assertThat(printMethods.optionsOf(bag)).isNotEmpty()
                .allSatisfy(option -> assertThat(option.productTypeCode()).isEqualTo("BAG_KRAFT_WHITE"));
        assertThat(agreeOn(List.of(box, bag))).isGreaterThan(5);
    }

    /** A template of {@code model} on a variant of its own, as an administrator's data would leave it. */
    private UUID template(String model) {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.customization_templates (id, variant_id, code, "
                        + "name, allowed_file_formats, max_file_size_mb, model_params_json) VALUES (?, ?, 'QA', 'QA', "
                        + "ARRAY['image/png'], 10, ?::jsonb)", id, ReferenceRows.product(entityManager).variantId(),
                model));
        return id;
    }

    /** How many options of {@code templates} the two resolvers were found equal on. */
    private int agreeOn(List<UUID> templates) throws Exception {
        int compared = 0;
        for (UUID template : templates) {
            for (PrintOption option : printMethods.optionsOf(template)) {
                String frozen = jdbc.queryForObject("SELECT CAST(product.effective_print_rule(?, ?, ?) AS text)",
                        String.class, template, option.methodCode(), option.printLayout());
                assertThat(frozen).as("SQL offers %s %s on %s", option.methodCode(), option.printLayout(), template)
                        .isNotNull();
                assertThat(jdbc.queryForObject("SELECT product.print_rule_fingerprint(CAST(? AS jsonb))",
                        String.class, frozen)).as("%s %s on %s", option.methodCode(), option.printLayout(), template)
                        .isEqualTo(option.fingerprint()).isEqualTo(PrintRuleFingerprint.of(option));
                // Where each value came from, in the Java shape (S8): the same keys, the same tiers.
                assertThat(jdbc.queryForObject("SELECT (CAST(? AS jsonb) -> 'sources') = CAST(? AS jsonb)",
                        Boolean.class, frozen, json.writeValueAsString(option.sources())))
                        .as("sources of %s %s on %s: SQL %s, Java %s", option.methodCode(), option.printLayout(),
                                template, frozen, option.sources()).isTrue();
                compared++;
            }
            List<String> sqlOffers = jdbc.queryForList("""
                    SELECT m.code || ' ' || l.layout FROM product.print_methods m
                     CROSS JOIN (VALUES ('ONE_SIDE'), ('TWO_SIDES'), ('FULL_WRAP')) AS l (layout)
                     WHERE product.effective_print_rule(?, m.code, l.layout) IS NOT NULL""", String.class, template);
            assertThat(sqlOffers).as("the options of %s", template).containsExactlyInAnyOrderElementsOf(
                    printMethods.optionsOf(template).stream().map(o -> o.methodCode() + " " + o.printLayout())
                            .toList());
        }
        return compared;
    }
}
