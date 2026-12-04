package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270203000200 on the real upgrade path (owner decision 2026-12-01: a template describes where the artwork sits,
 * nothing for the press): a tapered cup's band is measured again without its glue flap - the pinned 269.39 x 117.43
 * mm of the 90/60/110 cup - a straight one is pi x its top diameter wide, a bag's sides are left as they were; the seam,
 * glue flap, bottom fold, safe margin and bleed are gone, and every template's print version moves on.
 */
class PrintConfigPlacementOnlyMigrationUpgradeTest {

    private static final String BEFORE = "20270203000100";
    private static final String MIGRATION = "20270203000200";

    @Test
    void theBandsAreMeasuredAgainWithoutTheFlapAndThePressFieldsAreGone() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID tapered = UUID.randomUUID();
            UUID straight = UUID.randomUUID();
            UUID bag = UUID.randomUUID();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // Templates as the application wrote them before; the variants are not the subject (FKs off).
                RawSql.update(db, "SET session_replication_role = replica");
                template(db, tapered, "CUP-T", """
                        {"kind":"parametric-cup","topDiameterMm":90,"bottomDiameterMm":60,"heightMm":110,"rimMm":3,
                         "seamMm":8,"bandTopOffsetMm":6,"bandBottomOffsetMm":8,"material":"paper-white"}""");
                area(db, tapered, "BODY", 279.67, 120.85, """
                        {"type":"annular-sector","innerRadiusMm":230.04,"outerRadiusMm":327.05,"sweepRad":0.87,
                         "seamMm":8}""");
                template(db, straight, "CUP-S", """
                        {"kind":"parametric-cup","topDiameterMm":80,"bottomDiameterMm":80,"heightMm":100,"rimMm":3,
                         "seamMm":8,"bandTopOffsetMm":5,"bandBottomOffsetMm":5,"material":"paper-white"}""");
                area(db, straight, "BODY", 259.33, 90, "{\"type\":\"rect\"}");
                template(db, bag, "BAG-M", """
                        {"kind":"parametric-bag","widthMm":260,"gussetMm":120,"heightMm":320,"topFoldMm":40,
                         "glueFlapMm":20,"bottomFoldMm":72,"handle":"twisted","material":"kraft-brown"}""");
                area(db, bag, "FRONT", 260, 280, "{\"type\":\"rect\"}");
                RawSql.update(db, "SET session_replication_role = DEFAULT");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(size(db, tapered)).isEqualTo("269.39 x 117.43");
                assertThat(size(db, straight)).isEqualTo("251.33 x 90.00");
                assertThat(size(db, bag)).isEqualTo("260.00 x 280.00");

                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM product.customization_templates
                         WHERE jsonb_exists_any(model_params_json, array['seamMm', 'glueFlapMm', 'bottomFoldMm'])""")
                ).isZero();
                assertThat(RawSql.number(db,
                        "SELECT count(*) FROM product.print_areas WHERE jsonb_exists(shape_json, 'seamMm')")).isZero();
                assertThat(RawSql.text(db, "SELECT shape_json ->> 'innerRadiusMm' FROM product.print_areas "
                        + "WHERE template_id = ?", tapered)).isEqualTo("230.04");
                assertThat(RawSql.number(db, "SELECT count(*) FROM product.customization_templates "
                        + "WHERE print_version = 1 AND version = 1")).isEqualTo(3);
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns
                         WHERE table_schema = 'product' AND table_name = 'print_areas'
                           AND column_name IN ('safe_margin_mm', 'bleed_mm')""")).isZero();
            }
        }
    }

    private static void template(Connection db, UUID id, String code, String model) throws Exception {
        RawSql.update(db, """
                INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats,
                    max_file_size_mb, model_params_json)
                VALUES (?, ?, ?, ?, ARRAY['image/png'], 20, ?::jsonb)""", id, UUID.randomUUID(), code, code, model);
    }

    private static void area(Connection db, UUID template, String code, double width, double height, String shape)
            throws Exception {
        RawSql.update(db, """
                INSERT INTO product.print_areas (id, template_id, code, name, x_mm, y_mm, width_mm, height_mm,
                    safe_margin_mm, bleed_mm, shape_json, uv_mapping_json)
                VALUES (?, ?, ?, ?, 0, 0, ?, ?, 3, 2, ?::jsonb, '{"meshPart":"body"}'::jsonb)""",
                UUID.randomUUID(), template, code, code, width, height, shape);
    }

    private static String size(Connection db, UUID template) throws Exception {
        return RawSql.text(db, "SELECT width_mm::text || ' x ' || height_mm::text FROM product.print_areas "
                + "WHERE template_id = ?", template);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
