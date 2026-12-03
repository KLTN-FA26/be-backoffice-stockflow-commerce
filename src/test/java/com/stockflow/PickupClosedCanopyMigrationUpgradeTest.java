package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270221030000 on the real upgrade path (owner decision 2026-12-03, vehicle types are closed boxes): the PICKUP
 * preset the baseline wrote as an open bed (1500 x 1140 x 500 mm) becomes a pickup with a closed canopy, 1050 mm high.
 * Only a row that still has the old preset geometry changes; a figure a warehouse manager set is never overridden.
 * The migration's own SQL is run again on the same database for the admin-changed cases (a migration runs once, so
 * that is the only way to ask it twice without a container each).
 */
class PickupClosedCanopyMigrationUpgradeTest {

    private static final String MIGRATION = "20270221030000";
    private static final String PICKUP = "SELECT inner_length_mm || 'x' || inner_width_mm || 'x' || inner_height_mm || ' g' "
            + "|| gusset_mm || ' ' || max_payload_kg || ' ' || name || ' v' || version FROM fulfillment.vehicle_type "
            + "WHERE code = 'PICKUP'";

    @Test
    void theOldPresetBecomesAClosedCanopyAndAnEditedRowIsLeftAlone() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, versionBefore(postgres)).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                assertThat(RawSql.text(db, PICKUP)).as("the baseline's open bed")
                        .isEqualTo("1500x1140x500 g0 800.000 Pickup truck (xe bán tải) v0");
                String others = "SELECT string_agg(code || ':' || inner_height_mm, ',' ORDER BY code) FROM "
                        + "fulfillment.vehicle_type WHERE code <> 'PICKUP'";
                String othersBefore = RawSql.text(db, others);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, PICKUP)).as("only the height changes: length, width, payload and name stay; "
                        + "version is raised").isEqualTo("1500x1140x1050 g0 800.000 Pickup truck (xe bán tải) v1");
                assertThat(RawSql.text(db, "SELECT door_width_mm IS NULL AND door_height_mm IS NULL FROM "
                        + "fulfillment.vehicle_type WHERE code = 'PICKUP'")).isEqualTo("t");
                assertThat(RawSql.text(db, others)).as("no other vehicle type is touched").isEqualTo(othersBefore);

                String migration = new ClassPathResource("db/migration/V" + MIGRATION + "__fulfillment_pickup_closed_canopy"
                        + ".sql").getContentAsString(StandardCharsets.UTF_8);

                // An admin set the height to 1200: the preset values are gone, nothing is overridden.
                RawSql.update(db, "UPDATE fulfillment.vehicle_type SET inner_height_mm = 1200 WHERE code = 'PICKUP'");
                db.createStatement().execute(migration);
                assertThat(RawSql.number(db, "SELECT inner_height_mm FROM fulfillment.vehicle_type WHERE code = 'PICKUP'"))
                        .isEqualTo(1200);

                // An admin narrowed the bed and left the old height: still an edited row.
                RawSql.update(db, "UPDATE fulfillment.vehicle_type SET inner_height_mm = 500, inner_width_mm = 1100 "
                        + "WHERE code = 'PICKUP'");
                db.createStatement().execute(migration);
                assertThat(RawSql.text(db, PICKUP)).startsWith("1500x1100x500 ");

                // An admin gave it a door: edited too.
                RawSql.update(db, "UPDATE fulfillment.vehicle_type SET inner_width_mm = 1140, door_height_mm = 400 "
                        + "WHERE code = 'PICKUP'");
                db.createStatement().execute(migration);
                assertThat(RawSql.text(db, PICKUP)).startsWith("1500x1140x500 ");

                // Back on the old preset: the statement is a no-op on a row already migrated and changes the old one.
                RawSql.update(db, "UPDATE fulfillment.vehicle_type SET door_height_mm = NULL WHERE code = 'PICKUP'");
                db.createStatement().execute(migration);
                assertThat(RawSql.text(db, PICKUP)).startsWith("1500x1140x1050 ");
                db.createStatement().execute(migration);
                assertThat(RawSql.text(db, PICKUP)).startsWith("1500x1140x1050 ");
            }
        }
    }

    /**
     * The last migration before the one under test, read from the migrations themselves: which migrations precede it
     * depends on what is merged (Flyway refuses a target no migration has).
     */
    private static String versionBefore(PostgreSQLContainer<?> postgres) {
        org.flywaydb.core.api.MigrationVersion migration = org.flywaydb.core.api.MigrationVersion.fromVersion(MIGRATION);
        return java.util.Arrays.stream(flyway(postgres, MIGRATION).info().all())
                .map(org.flywaydb.core.api.MigrationInfo::getVersion)
                .filter(v -> v != null && v.compareTo(migration) < 0)
                .max(Comparable::compareTo).orElseThrow().getVersion();
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
