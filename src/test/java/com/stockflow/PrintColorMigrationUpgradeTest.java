package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270414000100 on the real upgrade path (task 5.1): the demo paper cup template made black only before the
 * migration leaves its variant one "at most 1 colour" exception per method and layout its type offers, and its rule
 * keeps one colour while white is the method's again; a full-colour template's rule does not move, fingerprint
 * included; print_color is gone.
 */
class PrintColorMigrationUpgradeTest {

    private static final String BEFORE = "20270413000100";
    private static final String MIGRATION = "20270414000100";
    private static final String TEMPLATE = "md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid";

    @Test
    void aBlackOnlyTemplateBecomesAOneColourExceptionAndTheColumnGoes() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // Another full-colour template keeps its rule; read it before. The demo seed may hold no other
                // template offering screen printing: then there is nothing to compare.
                String others = """
                        FROM product.customization_templates ct
                         WHERE ct.id <> %s AND ct.print_color = 'FULL_COLOR'
                           AND product.effective_print_rule(ct.id, 'SCREEN', 'ONE_SIDE') IS NOT NULL""".formatted(TEMPLATE);
                String other = RawSql.number(db, "SELECT count(*) " + others) == 0 ? null
                        : RawSql.text(db, "SELECT ct.id::text " + others + " ORDER BY ct.id LIMIT 1");
                String otherBefore = other == null ? null : RawSql.text(db, "SELECT product.effective_print_rule('"
                        + other + "', 'SCREEN', 'ONE_SIDE')::text");
                RawSql.update(db, "UPDATE product.customization_templates SET print_color = 'BLACK_ONLY' WHERE id = "
                        + TEMPLATE);
                long cells = RawSql.number(db, """
                        SELECT count(*) FROM product.print_method_rules r
                          JOIN product.print_product_type_materials m ON m.print_product_type_id = r.print_product_type_id
                          JOIN product.customization_templates ct ON ct.id = %s
                         WHERE m.material = ct.model_params_json ->> 'material' AND m.type_status = 'ACTIVE'
                        """.formatted(TEMPLATE));
                assertThat(cells).isPositive();
                assertThat(RawSql.text(db, "SELECT product.effective_print_rule(" + TEMPLATE
                        + ", 'SCREEN', 'ONE_SIDE') ->> 'whiteInk'")).isEqualTo("false");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM product.print_variant_rules x
                          JOIN product.customization_templates ct ON ct.variant_id = x.variant_id AND ct.id = %s
                         WHERE x.allowed AND x.max_colours = 1""".formatted(TEMPLATE))).isEqualTo(cells);
                assertThat(RawSql.text(db, "SELECT product.effective_print_rule(" + TEMPLATE
                        + ", 'SCREEN', 'ONE_SIDE') ->> 'maxColours'")).isEqualTo("1");
                assertThat(RawSql.text(db, "SELECT product.effective_print_rule(" + TEMPLATE
                        + ", 'SCREEN', 'ONE_SIDE') #>> '{sources,maxColours}'")).isEqualTo("EXCEPTION");
                assertThat(RawSql.text(db, "SELECT product.effective_print_rule(" + TEMPLATE
                        + ", 'SCREEN', 'ONE_SIDE') ->> 'whiteInk'")).isEqualTo("true");
                if (other != null) {
                    assertThat(RawSql.text(db, "SELECT product.effective_print_rule('" + other
                            + "', 'SCREEN', 'ONE_SIDE')::text")).isEqualTo(otherBefore);
                }
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns
                         WHERE table_schema = 'product' AND table_name = 'customization_templates'
                           AND column_name = 'print_color'""")).isZero();
            }
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
