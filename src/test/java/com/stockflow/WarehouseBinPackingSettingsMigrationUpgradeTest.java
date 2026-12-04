package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270315000100 on the real upgrade path (owner decision 2026-12-04; kltn-docs 06 §4.6, C43 re-decided): warehouses
 * written before it keep a factor of 70% or more, one below is raised to exactly 70%, and every one takes the 10 mm
 * clearance; from then on the factor stays in [0.7, 1] and the clearance in 0..50 mm.
 */
class WarehouseBinPackingSettingsMigrationUpgradeTest {

    private static final String BEFORE = "20270312000100";
    private static final String MIGRATION = "20270315000100";

    @Test
    void aFactorBelowSeventyIsRaisedAndEveryWarehouseTakesTenMillimetres() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, "
                        + "map_width, map_height, version, created_at, utilization_factor) VALUES "
                        + "(gen_random_uuid(), 'Kho thap', 'ACTIVE', 'UPLO', '1 Hue', 'M', 40, 25, 3, NOW(), 0.15), "
                        + "(gen_random_uuid(), 'Kho vua', 'ACTIVE', 'UPMI', '2 Hue', 'M', 40, 25, 0, NOW(), 0.85), "
                        + "(gen_random_uuid(), 'Kho day', 'INACTIVE', 'UPHI', '3 Hue', 'M', 30, 20, 1, NOW(), 1)");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT prefix || ':' || utilization_factor || ':' || bin_clearance_mm "
                        + "|| ':' || status || ':' || version FROM warehouse.warehouse WHERE prefix LIKE 'UP%' "
                        + "ORDER BY prefix"))
                        .as("15% raised to 70%, the others kept; 10 mm everywhere; nothing else touched")
                        .containsExactly("UPHI:1.0000:10:INACTIVE:1", "UPLO:0.7000:10:ACTIVE:3",
                                "UPMI:0.8500:10:ACTIVE:0");
                RawSql.refusedBy(db, "ck_warehouse_utilization_factor", "C43: 70% or more",
                        "UPDATE warehouse.warehouse SET utilization_factor = 0.6999 WHERE prefix = 'UPMI'");
                RawSql.refusedBy(db, "ck_warehouse_bin_clearance_mm", "at most 50 mm",
                        "UPDATE warehouse.warehouse SET bin_clearance_mm = 51 WHERE prefix = 'UPMI'");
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
