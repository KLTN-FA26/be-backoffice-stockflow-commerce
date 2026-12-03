package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270211000100 on the real upgrade path (kltn-docs 13 BR-19, owner decisions Q15, Q16 of 2026-12-02): every variant
 * gets a slug from its SKU, the second of two SKUs folding to the same slug a suffix of its id; every ACTIVE variant
 * of a PUBLISHED product - what the storefront shows today - is marked as of its product's publication, nothing else.
 */
class VariantPublicationMigrationUpgradeTest {

    private static final String BEFORE = "20270210000500";
    private static final String PUBLICATION = "20270211000100";

    private static final UUID ON_SALE = UUID.randomUUID();
    private static final UUID ON_SALE_TWIN = UUID.randomUUID();
    private static final UUID BLOCKED = UUID.randomUUID();
    private static final UUID DRAFT_PRODUCT_VARIANT = UUID.randomUUID();

    @Test
    void slugsFromSkusAndTodaysStorefrontMarked() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, PUBLICATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(PUBLICATION);

                assertThat(RawSql.text(db, "SELECT slug FROM product.variants WHERE id = ?", ON_SALE))
                        .as("the SKU folded like a product's code").isEqualTo("upg-cup-12");
                assertThat(RawSql.text(db, "SELECT slug FROM product.variants WHERE id = ?", ON_SALE_TWIN))
                        .as("a later SKU folding to the same slug gets the last 8 hex digits of its id")
                        .isEqualTo("upg-cup-12-" + ON_SALE_TWIN.toString().replace("-", "").substring(24));
                assertThat(RawSql.texts(db, "SELECT sku FROM product.variants WHERE published_at IS NOT NULL "
                        + "AND published_by = 'editor' AND first_published_at = published_at ORDER BY sku"))
                        .as("only the ACTIVE variants of the PUBLISHED product, as of its publication")
                        .containsExactly("UPG-CUP-12", "UPG-CUP.12");
                assertThat(RawSql.number(db, "SELECT count(*) FROM product.variants WHERE id IN (?, ?) "
                        + "AND published_at IS NULL", BLOCKED, DRAFT_PRODUCT_VARIANT))
                        .as("a BLOCKED variant, and the variants of a product not published, are not marked")
                        .isEqualTo(2);

                RawSql.refused(db, "a slug that has been on the storefront is frozen",
                        "UPDATE product.variants SET slug = 'other' WHERE id = ?", ON_SALE);
                RawSql.refused(db, "an obsolete variant is never marked",
                        "UPDATE product.variants SET status = 'OBSOLETE', obsoleted_at = now() WHERE id = ?", ON_SALE);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        // Written with triggers off, as the old rules let them be: what is tested is the migration on rows that
        // existed. CHECKs still hold.
        RawSql.update(db, "SET session_replication_role = replica");
        UUID published = UUID.randomUUID();
        UUID draft = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO product.products (id, code, name, slug, status, kind, version, created_at, "
                + "published_at, last_modified_by, approved_by, approved_at) VALUES (?, 'UPGCUP', 'cup', 'upg-cup', "
                + "'PUBLISHED', 'CUSTOMIZABLE', 0, NOW(), TIMESTAMPTZ '2026-11-20 10:00+07', 'editor', "
                + "gen_random_uuid(), NOW())", published);
        RawSql.update(db, "INSERT INTO product.products (id, code, name, slug, status, kind, version, created_at) "
                + "VALUES (?, 'UPGBOX', 'box', 'upg-box', 'DRAFT', 'CUSTOMIZABLE', 0, NOW())", draft);
        String variant = "INSERT INTO product.variants (id, product_id, sku, name, status, is_default, "
                + "attribute_signature, position, version, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?)";
        RawSql.update(db, variant, ON_SALE, published, "UPG-CUP-12", "12oz", "ACTIVE", true, "DEFAULT", 0,
                java.sql.Timestamp.valueOf("2026-11-01 08:00:00"));
        RawSql.update(db, variant, ON_SALE_TWIN, published, "UPG-CUP.12", "12oz B", "ACTIVE", false, "S:B", 1,
                java.sql.Timestamp.valueOf("2026-11-02 08:00:00"));
        RawSql.update(db, variant, BLOCKED, published, "UPG-CUP-16", "16oz", "BLOCKED", false, "S:16", 2,
                java.sql.Timestamp.valueOf("2026-11-03 08:00:00"));
        RawSql.update(db, variant, DRAFT_PRODUCT_VARIANT, draft, "UPG-BOX", "box", "ACTIVE", true, "DEFAULT", 0,
                java.sql.Timestamp.valueOf("2026-11-04 08:00:00"));
        RawSql.update(db, "SET session_replication_role = origin");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
