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
 * V20270131000100 on the real upgrade path (role screens, wave 2; HOP-DONG-API-2 §B1.1): Sales lose the two design
 * writes only the customer uses (KE-HOACH §0 Q11), the customer and the administrator keep them; the Sales shipping
 * estimate is granted to the three roles that quote and to no one else; and exactly the roles whose grants changed
 * move their authorisation version (ADR-0008).
 */
class RoleScreensW2PermissionsMigrationUpgradeTest {

    private static final String BEFORE = "20270130000100";
    private static final String MIGRATION = "20270131000100";

    private static final List<String> SYSTEM_ROLES = List.of("SYSTEM_ADMIN", "SALES_MANAGER", "SALES_STAFF",
            "ACCOUNTANT", "PRODUCTION_COORDINATOR", "WAREHOUSE_MANAGER", "WAREHOUSE_STAFF", "CUSTOMER");

    private static final List<String> DESIGN_WRITES = List.of("design-designs:CREATE", "design-designs:UPDATE");
    private static final List<String> ESTIMATES = List.of("sales-quote-shipping-estimates:CREATE",
            "sales-quote-shipping-estimates:READ");

    @Test
    void salesLoseTheDesignWritesAndTheQuotingRolesGainTheEstimate() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                for (String code : DESIGN_WRITES) {
                    assertThat(systemHolders(db, code)).as(code)
                            .containsExactly("CUSTOMER", "SALES_STAFF", "SYSTEM_ADMIN");
                }
                Map<String, Long> before = versions(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                // Only the customer designs; the administrator holds everything.
                for (String code : DESIGN_WRITES) {
                    assertThat(systemHolders(db, code)).as(code).containsExactly("CUSTOMER", "SYSTEM_ADMIN");
                }
                assertThat(grantsOf(db, "SALES_STAFF")).as("Sales still read the designs a request is open on")
                        .contains("design-designs:READ", "design-designs:VIEW_PAGE");

                // The estimate: the roles that quote, never the customer.
                for (String code : ESTIMATES) {
                    assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE code = ?", code))
                            .as(code).isOne();
                    assertThat(systemHolders(db, code)).as(code)
                            .containsExactly("SALES_MANAGER", "SALES_STAFF", "SYSTEM_ADMIN");
                }
                assertThat(grantsOf(db, "CUSTOMER")).doesNotContainAnyElementsOf(ESTIMATES);

                // ADR-0008: every role whose grants changed moves once; the others do not.
                Map<String, Long> after = versions(db);
                for (String role : List.of("SYSTEM_ADMIN", "SALES_MANAGER", "SALES_STAFF")) {
                    assertThat(after.get(role)).as(role).isEqualTo(before.get(role) + 1);
                }
                for (String role : List.of("ACCOUNTANT", "PRODUCTION_COORDINATOR", "WAREHOUSE_MANAGER",
                        "WAREHOUSE_STAFF", "CUSTOMER")) {
                    assertThat(after.get(role)).as(role).isEqualTo(before.get(role));
                }
            }
        }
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
        assertThat(versions).containsKeys(SYSTEM_ROLES.toArray(String[]::new));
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
