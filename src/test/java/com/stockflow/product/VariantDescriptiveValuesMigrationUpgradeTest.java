package com.stockflow.product;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270222000100 on the real upgrade path: a descriptive attribute's value moves from the product to each of its
 * variants (kltn-docs 13 chốt lại 2026-12-04). A product's value is copied to every variant of it, another product's
 * variant gets none, and the product-level table is gone. Rows are written with triggers off, as the other upgrade
 * tests do; that the new table refuses what it should is {@code tools/db/qa/01_warehouse_pim.sql}'s.
 */
class VariantDescriptiveValuesMigrationUpgradeTest {

    private static final String MIGRATION = "20270222000100";

    @Test
    void eachVariantGetsItsProductsValuesAndTheProductTableIsDropped() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, newestBefore(postgres)).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID material = UUID.randomUUID();
                UUID paper = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO product.attributes (id, code, name, data_type) VALUES (?, 'UPG_MATERIAL', 'Chất liệu',"
                        + " 'SELECT')", material);
                RawSql.update(db, "INSERT INTO product.attribute_values (id, attribute_id, code, label) VALUES (?, ?, "
                        + "'PAPER', 'Giấy')", paper, material);
                UUID cup = product(db, "CUP");
                UUID other = product(db, "OTHER");
                UUID small = variant(db, cup, "CUP-12");
                UUID large = variant(db, cup, "CUP-16");
                UUID foreign = variant(db, other, "OTHER-1");
                UUID declared = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO product.product_attributes (id, product_id, attribute_id, role) "
                        + "VALUES (?, ?, ?, 'DESCRIPTIVE')", declared, cup, material);
                RawSql.update(db, "INSERT INTO product.product_descriptive_values (id, product_attribute_id, "
                        + "attribute_value_id) VALUES (?, ?, ?)", UUID.randomUUID(), declared, paper);
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT to_regclass('product.product_descriptive_values')::text"))
                        .as("the product-level table is gone").isNull();
                assertThat(RawSql.texts(db, "SELECT variant_id::text || ' ' || attribute_value_id::text FROM "
                        + "product.variant_descriptive_values WHERE product_attribute_id = ?", declared))
                        .as("each variant of the product holds the product's value")
                        .containsExactlyInAnyOrder(small + " " + paper, large + " " + paper);
                assertThat(RawSql.number(db, "SELECT count(*) FROM product.variant_descriptive_values "
                        + "WHERE variant_id = ?", foreign)).as("another product's variant gets nothing").isZero();
            }
        }
    }

    private static UUID product(Connection db, String code) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO product.products (id, code, name) VALUES (?, ?, ?)", id, code + "-" + tag(id),
                code);
        return id;
    }

    private static UUID variant(Connection db, UUID product, String sku) throws SQLException {
        UUID id = UUID.randomUUID();
        RawSql.update(db, "INSERT INTO product.variants (id, product_id, sku, name, attribute_signature, slug) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, product, sku + "-" + tag(id), sku, sku, "upg-" + id);
        return id;
    }

    /** Codes and SKUs are upper-case tokens (ck_products_code, ck_variants_sku). */
    private static String tag(UUID id) {
        return id.toString().substring(0, 8).toUpperCase();
    }

    /** The newest migration before this one, whatever merged in between. */
    private static String newestBefore(PostgreSQLContainer<?> postgres) {
        MigrationVersion ours = MigrationVersion.fromVersion(MIGRATION);
        return Arrays.stream(flyway(postgres, MIGRATION).info().all())
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull)
                .filter(version -> version.compareTo(ours) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow()
                .getVersion();
    }

    private static Connection connect(PostgreSQLContainer<?> postgres) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
