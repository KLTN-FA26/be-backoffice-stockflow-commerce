package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The budget estimate migration ({@code ordering_quote_shipping_budget_estimate}) on the real upgrade path
 * (HOP-DONG-API §2.2): the vehicle estimates written before it - an on-demand run and the snapshot of a send - stay as
 * they were, read as method VEHICLES, and still pass every rule of the table; the quote they belong to still moves (the
 * send-readiness trigger of the migration before it fires only on a move to SENT, so a quote sent before it is
 * answered and converted as before).
 */
class QuoteBudgetEstimateMigrationUpgradeTest {

    /** The versions are read from the files by their description, so renumbering the files moves nothing here. */
    private static final String BEFORE = versionOf("ordering_quote_line_batches_and_surcharge");
    private static final String MIGRATION = versionOf("ordering_quote_shipping_budget_estimate");

    private static String versionOf(String description) {
        try {
            var found = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__" + description + ".sql");
            if (found.length != 1) {
                throw new IllegalStateException(found.length + " migrations named " + description);
            }
            String name = java.util.Objects.requireNonNull(found[0].getFilename());
            return name.substring(1, name.indexOf("__"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void theVehicleEstimatesWrittenBeforeStayValidAsVehicles() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // The WF-02 demo quote, sent before the address existed, with the estimates role screens wave 2 kept.
                String quote = RawSql.text(db, "SELECT md5('demo:wf02:quote')::uuid::text");
                String user = RawSql.text(db, "SELECT id::text FROM identity.app_user ORDER BY id LIMIT 1");
                for (String kind : new String[] {"ON_DEMAND", "SENT"}) {
                    RawSql.update(db, """
                            INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint,
                                planned_delivery_batches, cartons, volume_m3, weight_kg, whole_vehicles,
                                per_batch_vehicles, computed_by, computed_at)
                            VALUES (gen_random_uuid(), ?::uuid, 1, ?, repeat('b', 64), 2, 60, 1.2, 130,
                                    CASE WHEN ? = 'ON_DEMAND' THEN '[]'::jsonb END,
                                    CASE WHEN ? = 'ON_DEMAND' THEN '{"options": []}'::jsonb END, ?::uuid, NOW())""",
                            quote, kind, kind, kind, user);
                }

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT method || ':' || kind || ':' || (status IS NULL) || ':' "
                        + "|| (budget IS NULL) FROM ordering.quote_shipping_estimate WHERE quote_id = ?::uuid "
                        + "ORDER BY kind", quote))
                        .containsExactly("VEHICLES:ON_DEMAND:true:true", "VEHICLES:SENT:true:true");
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint WHERE conname IN "
                        + "('ck_quote_shipping_estimate_budget_shape', 'ck_quote_shipping_estimate_priced', "
                        + "'ck_quote_shipping_estimate_sent_fee', 'ck_quote_shipping_estimate_on_demand') AND convalidated"))
                        .as("the new rules hold for the rows written before").isEqualTo(4);
                // A quote sent before the address existed still moves: the trigger is on the move to SENT only.
                assertThat(RawSql.update(db, "UPDATE ordering.quote SET terms = 'still answered' WHERE id = ?::uuid",
                        quote)).isEqualTo(1);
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
