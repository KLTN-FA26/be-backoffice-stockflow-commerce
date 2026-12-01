package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270203000130 on the real upgrade path (HOP-DONG-API §2.1): the eight freight codes are granted to exactly the roles
 * the plan names - the two granted by join to whoever already planned loads or booked vehicles before it ran - and
 * exactly the roles that gained a grant move their authorisation version, once (ADR-0008).
 */
class FreightPermissionsMigrationUpgradeTest {

    private static final String BEFORE = "20270203000120";
    private static final String MIGRATION = "20270203000130";

    @Test
    void theFreightCodesGoToTheNamedRolesAndToWhoPlansAndBooks() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                Set<String> planners = new HashSet<>(holders(db, "fulfillment-load-plans:CREATE"));
                planners.addAll(holders(db, "fulfillment-load-plans:UPDATE"));
                Set<String> bookers = new HashSet<>(holders(db, "fulfillment-dispatch:UPDATE"));
                assertThat(planners).as("someone plans loads").contains("WAREHOUSE_MANAGER");
                assertThat(bookers).as("someone books vehicles").contains("WAREHOUSE_MANAGER");
                Map<String, Long> before = RawSql.numbersByText(db, "SELECT code, version FROM identity.app_role");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(holders(db, "sales-freight-budget-settings:READ"))
                        .containsExactlyInAnyOrder("SALES_STAFF", "SALES_MANAGER", "SYSTEM_ADMIN");
                assertThat(holders(db, "sales-freight-budget-settings:UPDATE"))
                        .containsExactlyInAnyOrder("SALES_MANAGER", "SYSTEM_ADMIN");
                Set<String> switchReaders = new HashSet<>(planners);
                switchReaders.addAll(List.of("SALES_MANAGER", "SYSTEM_ADMIN"));
                assertThat(holders(db, "fulfillment-consolidation-settings:READ"))
                        .containsExactlyInAnyOrderElementsOf(switchReaders);
                assertThat(holders(db, "fulfillment-consolidation-settings:UPDATE")).containsExactly("SYSTEM_ADMIN");
                Set<String> overrunReaders = new HashSet<>(bookers);
                overrunReaders.addAll(List.of("SALES_MANAGER", "SYSTEM_ADMIN"));
                assertThat(holders(db, "fulfillment-freight-overruns:READ"))
                        .containsExactlyInAnyOrderElementsOf(overrunReaders);
                assertThat(holders(db, "fulfillment-freight-overruns:APPROVE"))
                        .containsExactlyInAnyOrder("SALES_MANAGER", "SYSTEM_ADMIN");
                for (String code : List.of("reporting-freight-pnl:VIEW_PAGE", "reporting-freight-pnl:READ")) {
                    assertThat(holders(db, code)).as(code)
                            .containsExactlyInAnyOrder("SALES_MANAGER", "ACCOUNTANT", "SYSTEM_ADMIN");
                }

                // ADR-0008: every role that gained a grant moved once; the others did not.
                Set<String> gained = new HashSet<>(List.of("SALES_STAFF", "SALES_MANAGER", "SYSTEM_ADMIN", "ACCOUNTANT"));
                gained.addAll(planners);
                gained.addAll(bookers);
                Map<String, Long> after = RawSql.numbersByText(db, "SELECT code, version FROM identity.app_role");
                assertThat(after.keySet()).containsExactlyInAnyOrderElementsOf(before.keySet());
                assertThat(gained).doesNotContain("CUSTOMER");
                for (Map.Entry<String, Long> role : before.entrySet()) {
                    long expected = role.getValue() + (gained.contains(role.getKey()) ? 1 : 0);
                    assertThat(after.get(role.getKey())).as(role.getKey()).isEqualTo(expected);
                }
            }
        }
    }

    /** Every role holding the code, by role code. */
    private static List<String> holders(Connection db, String permission) throws SQLException {
        return RawSql.texts(db, "SELECT r.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = "
                + "rp.role_id JOIN identity.permission p ON p.id = rp.permission_id WHERE p.code = ? ORDER BY 1",
                permission);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
