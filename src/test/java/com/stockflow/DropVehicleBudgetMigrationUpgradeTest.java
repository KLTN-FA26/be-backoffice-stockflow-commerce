package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270319000100 on the real upgrade path (owner decision 2026-12-05: the quote's vehicle budget goes, and the freight
 * P&L with it). Rows as the demo and the vehicle budget left them: the contingency setting and its log, a quote line
 * carrying a budget per carton, a vehicle budget estimate of a quote, the system roles holding the freight P&L and a
 * custom role holding it beside a kept permission. Afterwards: the setting's tables and the line's column are gone,
 * the estimate stays as it was (append-only history), nobody holds the freight P&L, every role that lost it moved its
 * version once, and the custom role keeps what still exists.
 */
class DropVehicleBudgetMigrationUpgradeTest {

    private static final String BEFORE = "20270317000200";
    private static final String LAST = "20270319000100";

    private static final String ROLE = "00000000-0000-4000-8000-0000000d0b01";
    private static final String ESTIMATE = "00000000-0000-4000-8000-0000000d0b02";

    @Test
    void theVehicleBudgetGoesAndItsHistoryStays() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);
                long managerVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'SALES_MANAGER'");
                long salesVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'SALES_STAFF'");
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM identity.role_permission rp
                          JOIN identity.app_role r ON r.id = rp.role_id
                          JOIN identity.permission p ON p.id = rp.permission_id
                         WHERE r.code = 'SALES_MANAGER' AND p.resource = 'reporting-freight-pnl'"""))
                        .as("the Sales Manager held the freight P&L").isPositive();

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(LAST);

                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.tables WHERE table_schema = 'ordering'
                           AND table_name IN ('freight_budget_setting', 'freight_budget_setting_change')""")).isZero();
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns WHERE table_schema = 'ordering'
                           AND table_name = 'quote_line' AND column_name = 'freight_budget_per_carton'""")).isZero();
                assertThat(RawSql.text(db, "SELECT method || ' ' || status || ' ' || budget::bigint "
                        + "FROM ordering.quote_shipping_estimate WHERE id = ?::uuid", ESTIMATE))
                        .as("a vehicle budget estimate stays as it was written").isEqualTo("BUDGET PRICED 1100000");

                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission "
                        + "WHERE resource = 'reporting-freight-pnl'")).isZero();
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SALES_MANAGER'"))
                        .as("lost the freight P&L: moved once").isEqualTo(managerVersion + 1);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'SALES_STAFF'"))
                        .as("never held it: unchanged").isEqualTo(salesVersion);
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.role_permission WHERE role_id = ?::uuid",
                        ROLE)).as("the custom role keeps what still exists").isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE id = ?::uuid", ROLE))
                        .isEqualTo(4);
                assertThat(RawSql.texts(db, """
                        SELECT r.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
                          JOIN identity.permission p ON p.id = rp.permission_id
                         WHERE p.code = 'sales-freight-budget-settings:READ' AND r.is_system ORDER BY r.code"""))
                        .as("the distance policy's permission stays").contains("SALES_MANAGER", "SALES_STAFF");
            }
        }
    }

    private static void seed(Connection db) throws Exception {
        // A vehicle budget estimate of a demo quote, as the budget service wrote it until 2026-12-05.
        RawSql.update(db, """
                INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint,
                    planned_delivery_batches, cartons, volume_m3, weight_kg, missing, method, origin_warehouse_id,
                    delivery_province_code, route_kind, contingency_percent, status, estimated_cost, budget, batches,
                    line_budgets, computed_by, computed_at, created_at)
                SELECT ?::uuid, q.id, 1, 'ON_DEMAND', repeat('a', 64), 1, 10, 0.600, 65.0, '[]', 'BUDGET',
                    md5('demo:wh:HCM')::uuid, '79', 'INTRA_PROVINCE', 10.00, 'PRICED', 1000000, 1100000, '[]', '[]',
                    (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), now(), now()
                  FROM ordering.quote q ORDER BY q.id LIMIT 1""", ESTIMATE);
        // A quote line carrying the budget of one carton a send wrote (VC-11).
        RawSql.update(db, "UPDATE ordering.quote_line SET freight_budget_per_carton = 7333.3333 "
                + "WHERE id = (SELECT id FROM ordering.quote_line ORDER BY id LIMIT 1)");
        // A custom role holding the freight P&L and one kept permission.
        RawSql.update(db, """
                INSERT INTO identity.app_role (id, code, name, is_system, data_scope, version, created_at)
                VALUES (?::uuid, 'SIM_FREIGHT', 'Sim freight', FALSE, 'ALL', 3, now())""", ROLE);
        RawSql.update(db, """
                INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at)
                SELECT gen_random_uuid(), ?::uuid, p.id, 0, now() FROM identity.permission p
                 WHERE p.code IN ('reporting-freight-pnl:READ', 'sales-freight-budget-settings:READ')""", ROLE);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
