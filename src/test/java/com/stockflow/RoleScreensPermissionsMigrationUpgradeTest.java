package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270130000100 on the real upgrade path (role screens, wave 1; HOP-DONG-API-1 §B2): the new permissions are copied
 * from the holders of the codes they split, roles created at run time included (QUYET-DINH F3), never to Sales or the
 * customer; the listed grants are revoked; {@code customer-customers:APPROVE} is retired, grants first; and exactly
 * the roles whose grants changed move their authorisation version (ADR-0008).
 */
class RoleScreensPermissionsMigrationUpgradeTest {

    private static final String BEFORE = "20270129000450";
    private static final String MIGRATION = "20270130000100";
    private static final String CUSTOM = "CUSTOM_EDITOR";

    private static final List<String> SYSTEM_ROLES = List.of("SYSTEM_ADMIN", "SALES_MANAGER", "SALES_STAFF",
            "ACCOUNTANT", "PRODUCTION_COORDINATOR", "WAREHOUSE_MANAGER", "WAREHOUSE_STAFF", "CUSTOMER");

    @Test
    void theNewCodesFollowTheirHoldersAndTheRevokesAndTheRetirementLand() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                customRole(db, "product-products:CREATE", "product-products:UPDATE", "einvoices:READ",
                        "einvoices:UPDATE", "production-orders:READ", "customer-legal-profiles:UPDATE",
                        "customer-customers:APPROVE");
                assertThat(holders(db, "customer-customers:APPROVE"))
                        .contains("SALES_MANAGER", "SALES_STAFF", "SYSTEM_ADMIN", CUSTOM);
                Map<String, Long> before = versions(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                // F3: a role created at run time gains every new code its old grants imply ...
                assertThat(grantsOf(db, CUSTOM)).contains("product-taxonomy:CREATE", "product-taxonomy:UPDATE",
                        "catalog-listings:UPDATE", "einvoice-mails:UPDATE", "einvoices-all-customers:READ",
                        "einvoice-provider-calls:READ", "production-dispatch:READ")
                        // ... keeps what it had, and loses the retired code with its row.
                        .contains("product-products:CREATE", "customer-legal-profiles:UPDATE")
                        .doesNotContain("customer-customers:APPROVE");
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE code = ?",
                        "customer-customers:APPROVE")).isZero();

                // The system roles, as §B2 expects them.
                assertThat(systemHolders(db, "product-taxonomy:CREATE")).containsExactly("SALES_MANAGER",
                        "SYSTEM_ADMIN");
                assertThat(systemHolders(db, "catalog-listings:UPDATE")).containsExactly("SALES_MANAGER",
                        "SYSTEM_ADMIN");
                assertThat(systemHolders(db, "einvoice-mails:UPDATE")).as("F1: copied before the revoke")
                        .containsExactly("ACCOUNTANT", "SALES_MANAGER", "SALES_STAFF", "SYSTEM_ADMIN");
                assertThat(systemHolders(db, "einvoices-all-customers:READ")).containsExactly("ACCOUNTANT",
                        "SALES_MANAGER", "SYSTEM_ADMIN");
                assertThat(systemHolders(db, "einvoice-provider-calls:READ")).containsExactly("ACCOUNTANT",
                        "SYSTEM_ADMIN");
                assertThat(systemHolders(db, "production-dispatch:READ")).containsExactly("PRODUCTION_COORDINATOR",
                        "SALES_MANAGER", "SYSTEM_ADMIN", "WAREHOUSE_MANAGER");
                assertThat(systemHolders(db, "einvoices:READ")).contains("SALES_STAFF");
                assertThat(systemHolders(db, "customer-legal-profiles:UPDATE")).doesNotContain("ACCOUNTANT");
                assertThat(grantsOf(db, "SALES_STAFF")).doesNotContain("fulfillment-load-estimates:CREATE",
                        "fulfillment-load-estimates:READ", "warehouse-capacity:READ", "warehouse-capacity:VIEW_PAGE",
                        "sales-producers:READ", "product-taxonomy:CREATE", "catalog-listings:UPDATE");
                assertThat(grantsOf(db, "SALES_MANAGER")).doesNotContain("customer-credit-requests:CREATE",
                        "customer-credit-requests:UPDATE", "design-designs:CREATE", "design-designs:UPDATE",
                        "design-quote-requests:UPDATE", "customer-payment-schedules:UPDATE");
                assertThat(grantsOf(db, "CUSTOMER")).doesNotContain("einvoices-all-customers:READ",
                        "einvoice-mails:UPDATE");

                // ADR-0008: every role whose grants changed moves once; the others do not.
                Map<String, Long> after = versions(db);
                for (String role : List.of("SYSTEM_ADMIN", "SALES_MANAGER", "SALES_STAFF", "ACCOUNTANT",
                        "PRODUCTION_COORDINATOR", "WAREHOUSE_MANAGER", CUSTOM)) {
                    assertThat(after.get(role)).as(role).isEqualTo(before.get(role) + 1);
                }
                assertThat(after.get("WAREHOUSE_STAFF")).isEqualTo(before.get("WAREHOUSE_STAFF"));
                assertThat(after.get("CUSTOMER")).isEqualTo(before.get("CUSTOMER"));
            }
        }
    }

    /** A role created at run time on the VPS (is_system false), holding {@code codes}. */
    private static void customRole(Connection db, String... codes) throws SQLException {
        RawSql.update(db, "INSERT INTO identity.app_role (id, code, name, version, created_at, is_system, data_scope) "
                + "VALUES (gen_random_uuid(), ?, ?, 0, NOW(), FALSE, 'ALL')", CUSTOM, CUSTOM);
        for (String code : codes) {
            assertThat(RawSql.update(db, "INSERT INTO identity.role_permission (id, role_id, permission_id, version, "
                    + "created_at) SELECT gen_random_uuid(), r.id, p.id, 0, NOW() FROM identity.app_role r, "
                    + "identity.permission p WHERE r.code = ? AND p.code = ?", CUSTOM, code)).as(code).isEqualTo(1);
        }
    }

    private static List<String> holders(Connection db, String permission) throws SQLException {
        return RawSql.texts(db, "SELECT r.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = "
                + "rp.role_id JOIN identity.permission p ON p.id = rp.permission_id WHERE p.code = ? ORDER BY 1",
                permission);
    }

    private static List<String> systemHolders(Connection db, String permission) throws SQLException {
        return RawSql.texts(db, "SELECT r.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = "
                + "rp.role_id JOIN identity.permission p ON p.id = rp.permission_id WHERE p.code = ? AND r.is_system "
                + "ORDER BY 1", permission);
    }

    private static List<String> grantsOf(Connection db, String role) throws SQLException {
        return RawSql.texts(db, "SELECT p.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = "
                + "rp.role_id JOIN identity.permission p ON p.id = rp.permission_id WHERE r.code = ? ORDER BY 1", role);
    }

    private static Map<String, Long> versions(Connection db) throws SQLException {
        Map<String, Long> versions = RawSql.numbersByText(db, "SELECT code, version FROM identity.app_role");
        assertThat(versions).containsKeys(SYSTEM_ROLES.toArray(String[]::new)).containsKey(CUSTOM);
        return versions;
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
