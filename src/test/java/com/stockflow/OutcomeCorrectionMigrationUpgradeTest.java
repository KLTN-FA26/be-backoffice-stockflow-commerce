package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270331000700 - V20270331000900 on the real upgrade path (kltn-docs 09 §4.3 step 10, §5.1; 21 §4.4; delivery round
 * P6): two corrections of before - a delivery of three cartons corrected to a failure, and back - over a shipment
 * that keeps them. Afterwards: each counts the cartons received before and after it (a delivery every carton of the
 * shipment, a failure none), changed no carton row, and stays append-only; the statuses take DELIVERED_WITH_EXCEPTIONS
 * (32 characters); a delivery corrected to itself is still refused; the order may go back from DELIVERED to SHIPPED; the
 * invoice basis takes DELIVERY_CORRECTED.
 */
class OutcomeCorrectionMigrationUpgradeTest {

    private static final String BEFORE = "20270331000600";
    private static final String LAST = "20270331000900";
    private static final String SHIPMENT = "00000000-0000-4000-8000-0000000d6001";
    private static final String TO_FAILED = "00000000-0000-4000-8000-0000000d6002";
    private static final String BACK = "00000000-0000-4000-8000-0000000d6003";
    private static final String EDITOR = "md5('demo:user:editor')::uuid";

    @Test
    void theCorrectionsOfBeforeCountTheCartonsReceived() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270331000700",
                        "20270331000800", "20270331000900");

                assertThat(RawSql.texts(db, """
                        SELECT from_status || '>' || to_status || '|' || received_before || '|' || received_after || '|'
                               || carton_outcomes_changed
                          FROM fulfillment.delivery_outcome_correction WHERE shipment_id = ?::uuid
                         ORDER BY corrected_at""", SHIPMENT))
                        .containsExactly("DELIVERED>DELIVERY_FAILED|3|0|false", "DELIVERY_FAILED>DELIVERED|0|3|false");
                assertThat(RawSql.number(db, """
                        SELECT character_maximum_length FROM information_schema.columns
                         WHERE table_schema = 'fulfillment' AND table_name = 'delivery_outcome_correction'
                           AND column_name = 'to_status'""")).isEqualTo(32L);
                assertThat(RawSql.number(db, """
                        SELECT character_maximum_length FROM information_schema.columns
                         WHERE table_schema = 'invoicing' AND table_name = 'einvoice'
                           AND column_name = 'correction_basis'""")).isEqualTo(24L);
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.order_status_transition "
                        + "WHERE to_status = 'SHIPPED' AND from_status IN ('DELIVERED', 'DELIVERY_FAILED')"))
                        .isEqualTo(2L);

                RawSql.refusedBy(db, "append-only", "a backfilled correction rewritten",
                        "UPDATE fulfillment.delivery_outcome_correction SET received_after = 1 WHERE id = ?::uuid",
                        BACK);
                // Under replica: the triggers stand aside, the CHECK answers.
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.refusedBy(db, "ck_delivery_outcome_correction_statuses", "a delivery corrected to itself",
                        "INSERT INTO fulfillment.delivery_outcome_correction (id, shipment_id, from_status, to_status, "
                                + "reason, corrected_by, corrected_at, received_before, received_after) VALUES "
                                + "(gen_random_uuid(), ?::uuid, 'DELIVERED', 'DELIVERED', 'x', " + EDITOR
                                + ", now(), 3, 3)", SHIPMENT);
                RawSql.update(db, "SET session_replication_role = DEFAULT");
            }
        }
    }

    /** A delivered shipment of three cartons whose delivery was corrected to a failure and back, before P6. */
    private static void seed(Connection db) throws Exception {
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, """
                INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at,
                    handed_over_by, package_count, outcome_at, outcome_by, delivered_on, whole_order_handover,
                    created_at)
                VALUES (?::uuid, (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1), 'DELIVERED',
                    'SO-UP-D6-S1', md5('demo:wh:HCM')::uuid, now() - interval '30 days', now() - interval '20 days',
                    md5('demo:user:editor')::uuid, 3, now() - interval '10 days', md5('demo:user:editor')::uuid,
                    current_date - 10, true, now())""", SHIPMENT);
        RawSql.update(db, """
                INSERT INTO fulfillment.delivery_outcome_correction (id, shipment_id, from_status, to_status,
                    failure_reason, reason, corrected_by, corrected_at, undone_delivered_at)
                VALUES (?::uuid, ?::uuid, 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', 'sai', %s,
                        now() - interval '5 days', now() - interval '10 days'),
                       (?::uuid, ?::uuid, 'DELIVERY_FAILED', 'DELIVERED', NULL, 'đúng là đã giao', %s,
                        now() - interval '4 days', NULL)""".formatted(EDITOR, EDITOR), TO_FAILED, SHIPMENT, BACK,
                SHIPMENT);
        RawSql.update(db, "SET session_replication_role = DEFAULT");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
