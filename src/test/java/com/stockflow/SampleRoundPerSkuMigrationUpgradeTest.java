package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270305000100 on the real upgrade path (owner decision 2026-12-03, D137): every round kept before it gets every line
 * of its production order with the round's own answer (a reprint note too), a waiting round's lines wait; a legacy
 * photo of a two-line order keeps no line (it shows the whole round), one of a single-line order is attached to that
 * line; and a photo added afterwards must name its line.
 */
class SampleRoundPerSkuMigrationUpgradeTest {

    private static final String BEFORE = "20270303000600";
    private static final String MIGRATION = "20270305000100";
    /** Production orders sent and still live: their status can be put back to SAMPLE_PENDING within their CHECKs. */
    private static final String SENT = "(SELECT id FROM ordering.production_order WHERE sent_at IS NOT NULL "
            + "AND status NOT IN ('CANCELLED', 'CLOSED'))";

    @Test
    void legacyRoundsGetEveryLineWithTheirAnswer() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String two = RawSql.text(db, "SELECT production_order_id::text FROM ordering.production_order_line "
                        + "WHERE production_order_id IN " + SENT
                        + " ORDER BY production_order_id LIMIT 1");
                String one = RawSql.text(db, "SELECT production_order_id::text FROM ordering.production_order_line "
                        + "WHERE production_order_id <> ?::uuid AND production_order_id IN " + SENT
                        + " GROUP BY production_order_id HAVING count(*) = 1 "
                        + "ORDER BY production_order_id LIMIT 1", two);
                String user = RawSql.text(db, "SELECT id::text FROM identity.app_user ORDER BY id LIMIT 1");
                // Rows as the application left them: written with triggers and foreign keys off, only the shape matters.
                RawSql.update(db, "SET session_replication_role = replica");
                // A second line on the first order (another order line, so the order prints two SKUs).
                RawSql.update(db, "INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, "
                        + "sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum) SELECT "
                        + "md5('up:line2')::uuid, ?::uuid, gen_random_uuid(), 'UP-SKU-2', cartons, units_per_carton, "
                        + "design_snapshot_id, print_file_checksum FROM ordering.production_order_line "
                        + "WHERE production_order_id = ?::uuid LIMIT 1", two, two);
                RawSql.update(db, "UPDATE ordering.production_order SET status = 'SAMPLE_PENDING', "
                        + "sample_approval_required = true, production_started_at = NULL, "
                        + "expected_completion_date = coalesce(expected_completion_date, CURRENT_DATE + 10) "
                        + "WHERE id IN (?::uuid, ?::uuid)", two, one);
                round(db, "a1", two, 1, null, "REPRINT_REQUESTED", "logo 2 mm higher", user);
                round(db, "a2", two, 2, "'CUSTOMER_CHANGE'", "APPROVED", null, user);
                round(db, "b1", one, 1, null, null, null, user);
                for (String round : new String[] {"a1", "a1", "a2", "b1"}) {
                    RawSql.update(db, "INSERT INTO ordering.production_order_sample_media (id, sample_round_id, "
                            + "storage_key, file_name, content_type, size_bytes, uploaded_by, uploaded_at) VALUES "
                            + "(gen_random_uuid(), md5('up:" + round + "')::uuid, 'print-samples/up/' || "
                            + "gen_random_uuid() || '.jpg', 'up.jpg', 'image/jpeg', 1000, ?::uuid, NOW())", user);
                }
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT CASE r.id WHEN md5('up:a1')::uuid THEN 'a1' WHEN md5('up:a2')::uuid "
                        + "THEN 'a2' ELSE 'b1' END || ':' || coalesce(l.result, '-') || ':' "
                        + "|| coalesce(l.customer_note, '-') || ':' || (l.answered_by IS NOT NULL) "
                        + "FROM ordering.production_order_sample_round_line l "
                        + "JOIN ordering.production_order_sample_round r ON r.id = l.sample_round_id "
                        + "WHERE r.id IN (md5('up:a1')::uuid, md5('up:a2')::uuid, md5('up:b1')::uuid) ORDER BY 1"))
                        .as("every line of the order, with the round's answer; a waiting round's lines wait")
                        .containsExactly("a1:REPRINT_REQUESTED:logo 2 mm higher:true",
                                "a1:REPRINT_REQUESTED:logo 2 mm higher:true", "a2:APPROVED:-:true",
                                "a2:APPROVED:-:true", "b1:-:-:false");
                assertThat(RawSql.texts(db, "SELECT CASE m.sample_round_id WHEN md5('up:b1')::uuid THEN 'b1' ELSE 'a' "
                        + "END || ':' || CASE WHEN m.production_order_line_id IS NULL THEN 'whole round' "
                        + "WHEN l.production_order_id = ?::uuid THEN 'its line' ELSE 'another' END "
                        + "FROM ordering.production_order_sample_media m "
                        + "LEFT JOIN ordering.production_order_line l ON l.id = m.production_order_line_id "
                        + "WHERE m.storage_key LIKE 'print-samples/up/%' ORDER BY 1", one))
                        .as("a two-line order's photos show the whole round; a single-line order's, its line")
                        .containsExactly("a:whole round", "a:whole round", "a:whole round", "b1:its line");
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.production_order_sample_round "
                        + "WHERE last_reminded_on IS NOT NULL")).isZero();

                RawSql.refusedBy(db, "a photo or video names the SKU it shows", "a new photo names its line",
                        "INSERT INTO ordering.production_order_sample_media (id, sample_round_id, storage_key, "
                                + "file_name, content_type, size_bytes, uploaded_by, uploaded_at) VALUES "
                                + "(gen_random_uuid(), md5('up:b1')::uuid, 'print-samples/up/new.jpg', 'new.jpg', "
                                + "'image/jpeg', 1000, ?::uuid, NOW())", user);
                RawSql.refusedBy(db, "a SKU of a sample round is answered once", "a legacy answer stays",
                        "UPDATE ordering.production_order_sample_round_line SET customer_note = 'changed' "
                                + "WHERE sample_round_id = md5('up:a1')::uuid");
            }
        }
    }

    private static void round(Connection db, String key, String productionOrder, int no, String reason, String result,
                              String note, String user) throws Exception {
        RawSql.update(db, "INSERT INTO ordering.production_order_sample_round (id, production_order_id, round_no, "
                + "reprint_reason, opened_by, opened_at, result, customer_note, answered_by, answered_at) VALUES "
                + "(md5('up:" + key + "')::uuid, ?::uuid, " + no + ", " + (reason == null ? "NULL" : reason)
                + ", ?::uuid, NOW() - interval '2 days', " + (result == null ? "NULL" : "'" + result + "'") + ", "
                + (note == null ? "NULL" : "'" + note + "'") + ", " + (result == null ? "NULL" : "?::uuid") + ", "
                + (result == null ? "NULL" : "NOW()") + ")",
                result == null ? new Object[] {productionOrder, user} : new Object[] {productionOrder, user, user});
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
