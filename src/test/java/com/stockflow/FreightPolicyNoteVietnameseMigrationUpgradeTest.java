package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270308000100 on the real upgrade path (flow audit 2026-12-03 round 3, G5): the seeded version 1 of the shipping fee
 * policy, written with an English note, reads its note in Vietnamese afterwards, its figures unchanged, and the table
 * is append-only again - the trigger the migration set aside is back.
 */
class FreightPolicyNoteVietnameseMigrationUpgradeTest {

    private static final String BEFORE = "20270307000100";
    private static final String MIGRATION = "20270308000100";

    @Test
    void theSeededNoteReadsInVietnameseAndTheTableStaysAppendOnly() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                assertThat(RawSql.text(db, "SELECT note FROM ordering.freight_distance_policy WHERE version_no = 1"))
                        .startsWith("Example figures");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT note FROM ordering.freight_distance_policy WHERE version_no = 1"))
                        .isEqualTo("Số liệu ví dụ của kế hoạch giá ngày 03/12/2026; Quản lý kinh doanh đặt số liệu thực");
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM ordering.freight_distance_policy
                         WHERE version_no = 1 AND minimum_fee = 50000 AND rounding_step = 1000 AND saved_by IS NULL"""))
                        .isOne();
                RawSql.refusedBy(db, "append-only", "an update of a saved policy version",
                        "UPDATE ordering.freight_distance_policy SET note = 'x' WHERE version_no = 1");
            }
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
