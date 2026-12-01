package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270203000400 over plans written before it (VC-13; HOP-DONG-API §2.3): every existing plan ran as "consolidation
 * allowed", so it reads true and keeps combining what it combined; the column then has no default, so a plan written
 * without saying which rule it was created under is refused rather than silently taking one.
 */
class LoadPlanConsolidationMigrationUpgradeTest {

    /** Found by its name, not its version, so that renumbering the migration before a merge renames nothing here. */
    private static final String NAME = "__fulfillment_load_plan_consolidation_snapshot.sql";

    @Test
    void existingPlansConsolidateAndANewPlanMustSay() throws Exception {
        List<String> versions = new ArrayList<>();
        String migration = null;
        for (Resource file : new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql")) {
            String name = file.getFilename();
            String version = name.substring(1, name.indexOf("__"));
            versions.add(version);
            if (name.endsWith(NAME)) {
                migration = version;
            }
        }
        assertThat(migration).as("the migration of the consolidation snapshot").isNotNull();
        versions.sort(Comparator.comparing(java.math.BigInteger::new));
        String target = migration;
        String before = versions.get(versions.indexOf(migration) - 1);
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, before).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                long plans = RawSql.number(db, "SELECT count(*) FROM fulfillment.load_plan");
                assertThat(plans).as("the demo history holds plans written before the switch").isPositive();

                var result = flyway(postgres, target).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(target);

                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.load_plan WHERE consolidation_allowed"))
                        .isEqualTo(plans);
                assertThat(RawSql.text(db, "SELECT column_default FROM information_schema.columns WHERE table_schema "
                        + "= 'fulfillment' AND table_name = 'load_plan' AND column_name = 'consolidation_allowed'"))
                        .as("no default left").isNull();
                RawSql.refusedBy(db, "consolidation_allowed", "a plan says which rule it was created under", """
                        INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, revised_at)
                        VALUES (gen_random_uuid(), 'LP-UPGRADE-1', gen_random_uuid(),
                                (SELECT id FROM warehouse.warehouse ORDER BY id LIMIT 1), 'DRAFT', NOW())""");
                assertThat(RawSql.update(db, """
                        INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, revised_at,
                                                           consolidation_allowed)
                        VALUES (gen_random_uuid(), 'LP-UPGRADE-2', gen_random_uuid(),
                                (SELECT id FROM warehouse.warehouse ORDER BY id LIMIT 1), 'DRAFT', NOW(), FALSE)"""))
                        .isEqualTo(1);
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
