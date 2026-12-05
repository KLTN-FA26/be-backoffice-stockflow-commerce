package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270316000100 on the real upgrade path (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới): products waiting
 * for or past approval and variants ACTIVE or BLOCKED are written the old way, and come out in the four-status
 * lifecycle - a product submitted is a DRAFT again, one approved or suspended is UNPUBLISHED with when and why, a variant
 * on the storefront is PUBLISHED, an ACTIVE one of a product not PUBLISHED is UNPUBLISHED because of its product (so
 * republishing the product brings it back), and every other ACTIVE or BLOCKED one is UNPUBLISHED for its own cause - while Sales Staff
 * lose their product writes and product-lifecycle is retired, each role that lost a grant moving its version.
 */
class ProductLifecyclePublishMigrationUpgradeTest {

    private static final String BEFORE = "20270315000300";
    private static final String MIGRATION = "20270316000100";

    @Test
    void oldStatusesMapToTheNewLifecycle() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String editor = "(SELECT id FROM identity.app_user WHERE username = 'demo.editor')";
                String approver = "(SELECT id FROM identity.app_user WHERE username = 'demo.approver')";
                RawSql.update(db, "INSERT INTO product.brands (id, code, name, slug) "
                        + "VALUES (md5('up:brand')::uuid, 'UP-BRAND', 'Up', 'up-brand')");
                RawSql.update(db, "INSERT INTO product.products (id, code, name, status, brand_id, tax_class, "
                        + "submitted_by, submitted_at, version, created_at) VALUES (md5('up:pending')::uuid, "
                        + "'UP-PENDING', 'Up pending', 'PENDING_APPROVAL', md5('up:brand')::uuid, 'STANDARD', "
                        + editor + ", NOW(), 0, NOW())");
                RawSql.update(db, "INSERT INTO product.products (id, code, name, status, brand_id, tax_class, "
                        + "submitted_by, submitted_at, approved_by, approved_at, version, created_at) "
                        + "VALUES (md5('up:approved')::uuid, 'UP-APPROVED', 'Up approved', 'APPROVED', "
                        + "md5('up:brand')::uuid, 'STANDARD', " + editor + ", NOW(), " + approver + ", NOW(), 0, NOW())");
                RawSql.update(db, "INSERT INTO product.products (id, code, name, status, brand_id, tax_class, "
                        + "submitted_by, submitted_at, approved_by, approved_at, suspended_at, suspend_reason, version, "
                        + "created_at) VALUES (md5('up:inactive')::uuid, 'UP-INACTIVE', 'Up inactive', 'INACTIVE', "
                        + "md5('up:brand')::uuid, 'STANDARD', " + editor + ", NOW(), " + approver + ", NOW(), "
                        + "TIMESTAMPTZ '2027-03-01 10:00+07', 'Recall', 0, NOW())");
                RawSql.update(db, "INSERT INTO product.variants (id, product_id, sku, name, status, is_default, "
                        + "attribute_signature, position, version, created_at) VALUES "
                        + "(md5('up:v:active')::uuid, md5('up:approved')::uuid, 'UP-APPROVED-A', 'a', 'ACTIVE', TRUE, "
                        + "'DEFAULT', 0, 0, NOW()), "
                        + "(md5('up:v:blocked')::uuid, md5('up:approved')::uuid, 'UP-APPROVED-B', 'b', 'BLOCKED', FALSE, "
                        + "'X=B', 1, 0, NOW()), "
                        + "(md5('up:v:suspended')::uuid, md5('up:inactive')::uuid, 'UP-INACTIVE-A', 's', 'ACTIVE', TRUE, "
                        + "'DEFAULT', 0, 0, NOW())");
                // A variant of a demo PUBLISHED product blocked the old way: it had to be unmarked first.
                RawSql.update(db, "UPDATE product.variants SET status = 'BLOCKED', published_at = NULL, "
                        + "published_by = NULL WHERE sku = 'HOP-GIAY-DEMO-BLUE-PAPER'");
                long staffVersion = RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SALES_STAFF'");
                long adminVersion = RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SYSTEM_ADMIN'");
                long managerVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'SALES_MANAGER'");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT code || ':' || status || ':' || coalesce(unpublish_reason, '-') "
                        + "FROM product.products WHERE code LIKE 'UP-%' ORDER BY code")).containsExactly(
                        "UP-APPROVED:UNPUBLISHED:Chuyển từ trạng thái cũ (đã duyệt, chưa xuất bản)",
                        "UP-INACTIVE:UNPUBLISHED:Recall",
                        "UP-PENDING:DRAFT:-");
                assertThat(RawSql.text(db, "SELECT (unpublished_at = TIMESTAMPTZ '2027-03-01 10:00+07')::text "
                        + "FROM product.products WHERE code = 'UP-INACTIVE'")).as("the suspension's date is kept")
                        .isEqualTo("true");
                assertThat(RawSql.texts(db, "SELECT sku || ':' || status || ':' || coalesce(unpublished_cause, '-') "
                        + "|| ':' || (published_at IS NULL) FROM product.variants ORDER BY sku")).containsExactly(
                        "HOP-GIAY-DEMO-BLUE-PAPER:UNPUBLISHED:OWN:true",
                        "HOP-GIAY-DEMO-GREY-PAPER:PUBLISHED:-:false",
                        "LY-GIAY-DEMO-12OZ:PUBLISHED:-:false",
                        "UP-APPROVED-A:UNPUBLISHED:PRODUCT:true",
                        "UP-APPROVED-B:UNPUBLISHED:OWN:true",
                        "UP-INACTIVE-A:UNPUBLISHED:PRODUCT:true");

                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.role_permission rp "
                        + "JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p "
                        + "ON p.id = rp.permission_id WHERE r.code = 'SALES_STAFF' AND p.code IN "
                        + "('product-products:CREATE', 'product-products:UPDATE', 'product-variants:CREATE', "
                        + "'product-variants:UPDATE')")).as("Sales Staff write no product").isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission "
                        + "WHERE code = 'product-lifecycle:APPROVE'")).isZero();
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SALES_STAFF'"))
                        .isEqualTo(staffVersion + 1);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SYSTEM_ADMIN'"))
                        .as("it lost product-lifecycle:APPROVE").isEqualTo(adminVersion + 1);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SALES_MANAGER'"))
                        .as("it lost nothing").isEqualTo(managerVersion);

                RawSql.refusedBy(db, "ck_products_unpublished", "an UNPUBLISHED product says why",
                        "UPDATE product.products SET unpublish_reason = NULL WHERE code = 'UP-INACTIVE'");
                RawSql.refusedBy(db, "ck_variants_unpublished_cause", "an UNPUBLISHED variant says why",
                        "UPDATE product.variants SET unpublished_cause = NULL WHERE sku = 'UP-APPROVED-A'");
                // Autocommit: the deferred trigger fires at the end of the statement's own transaction.
                RawSql.refusedBy(db, "a PUBLISHED variant needs its product PUBLISHED", "01 §5",
                        "UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, "
                                + "published_at = NOW(), published_by = 'up' WHERE sku = 'UP-APPROVED-A'");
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
