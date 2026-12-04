package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270222000100 on the real upgrade path (XUAT3-KT, 04/12/2026; kltn-docs 08 §4: the labels print as one set and
 * "Đã kiểm thùng" needs the current version of every label printed): every carton that already had a label was printed
 * by the old flow - the web printed a session's labels right after the start - so it is given the version it has, when it
 * was issued and by whoever issued it; except a label an address change printed again (reason SPEC_CHANGED) that nobody
 * scanned yet, whose new version was never printed and stays "to print". A carton with no label has no mark. The new
 * table and the rule on the marks are there afterwards.
 */
class PrintSetMigrationUpgradeTest {

    private static final String BEFORE = "20270221030000";
    private static final String TARGET = "20270222000100";

    private static final UUID PRINTER = UUID.randomUUID();
    private static final UUID PACK = UUID.randomUUID();
    private static final Instant ISSUED = Instant.parse("2026-12-03T03:00:00Z");

    private static final UUID TO_CHECK_V1 = UUID.randomUUID();
    private static final UUID LABELED_V1 = UUID.randomUUID();
    private static final UUID ADDRESS_CHANGED_UNSCANNED = UUID.randomUUID();
    private static final UUID ADDRESS_CHANGED_SCANNED = UUID.randomUUID();
    private static final UUID TORN_UNSCANNED = UUID.randomUUID();
    private static final UUID NO_LABEL = UUID.randomUUID();

    @Test
    @DisplayName("XUAT3-KT: a label that was issued is 'printed' at its version, but not one an address change made and "
            + "nobody scanned; the print set table and the rule on the marks are there")
    void issuedLabelsAreBackfilledAsPrinted() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, TARGET).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270222000100");

                assertThat(printed(db, TO_CHECK_V1)).as("issued at the start, never scanned: printed v1").isEqualTo("1");
                assertThat(printedBy(db, TO_CHECK_V1)).isEqualTo(PRINTER.toString());
                assertThat(RawSql.text(db, "SELECT label_printed_at = labeled_at FROM fulfillment.package WHERE id = ?",
                        TO_CHECK_V1)).as("when it was issued").isEqualTo("t");
                assertThat(printed(db, LABELED_V1)).isEqualTo("1");
                assertThat(printed(db, ADDRESS_CHANGED_UNSCANNED))
                        .as("version 2 was made by an address change and nobody scanned it: still to print")
                        .isEqualTo("null");
                assertThat(printedBy(db, ADDRESS_CHANGED_UNSCANNED)).isEqualTo("null");
                assertThat(printed(db, ADDRESS_CHANGED_SCANNED)).as("scanned at version 2: it was in hand").isEqualTo("2");
                assertThat(printed(db, TORN_UNSCANNED)).as("a torn label's reprint was printed by the old flow")
                        .isEqualTo("2");
                assertThat(printed(db, NO_LABEL)).as("no label, no mark").isEqualTo("null");

                RawSql.refusedBy(db, "ck_package_label_printed", "a version beyond the label's own",
                        "UPDATE fulfillment.package SET label_printed_version = 5 WHERE id = ?", TO_CHECK_V1);
                RawSql.refusedBy(db, "ck_package_label_printed", "a mark of a carton with no label",
                        "UPDATE fulfillment.package SET label_printed_version = 1, label_printed_at = NOW(), "
                                + "label_printed_by = ? WHERE id = ?", PRINTER, NO_LABEL);
                RawSql.refusedBy(db, "ck_pack_print_set_count", "a set of no label",
                        "INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count) "
                                + "VALUES (gen_random_uuid(), ?, NOW(), ?, 0)", PACK, PRINTER);
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.pack_print_set"))
                        .as("no set was printed before: a session in progress prints it once").isZero();
            }
        }
    }

    private static String printed(Connection db, UUID carton) throws SQLException {
        return RawSql.text(db, "SELECT coalesce(label_printed_version::text, 'null') FROM fulfillment.package "
                + "WHERE id = ?", carton);
    }

    private static String printedBy(Connection db, UUID carton) throws SQLException {
        return RawSql.text(db, "SELECT coalesce(label_printed_by::text, 'null') FROM fulfillment.package WHERE id = ?",
                carton);
    }

    private static void seed(Connection db) throws SQLException {
        // Foreign keys and triggers off, as rows written before; CHECKs still hold.
        RawSql.update(db, "SET session_replication_role = replica");
        RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, status, version, created_at) VALUES "
                + "(?, ?, ?, 'ACTIVE', 0, NOW())", PRINTER, "upg-" + PRINTER, "upg-" + PRINTER + "@example.test");
        carton(db, TO_CHECK_V1, 1, "TO_CHECK", 1, null);
        carton(db, LABELED_V1, 2, "LABELED", 1, 1);
        carton(db, ADDRESS_CHANGED_UNSCANNED, 3, "LABELED", 2, 1);
        carton(db, ADDRESS_CHANGED_SCANNED, 4, "LABELED", 2, 2);
        carton(db, TORN_UNSCANNED, 5, "LABELED", 2, 1);
        carton(db, NO_LABEL, 6, "TO_CHECK", 0, null);
        print(db, ADDRESS_CHANGED_UNSCANNED, 2, "SPEC_CHANGED");
        print(db, ADDRESS_CHANGED_SCANNED, 2, "SPEC_CHANGED");
        print(db, TORN_UNSCANNED, 2, "TORN");
        RawSql.update(db, "SET session_replication_role = origin");
    }

    /** A shipping carton of one session: labelled at {@code version} (0: not yet), its label scanned at {@code verified}. */
    private static void carton(Connection db, UUID id, int number, String status, int version, Integer verified)
            throws SQLException {
        boolean labelled = version > 0;
        boolean checked = !"TO_CHECK".equals(status) || verified != null;
        RawSql.update(db, "INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, pick_line_id, "
                + "lpn, label_version, labeled_at, labeled_by, weight_kg, length_cm, width_cm, height_cm, dim_weight_kg, "
                + "checked_at, checked_by, label_verified_version, label_verified_at, label_verified_by) VALUES "
                + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, PACK, number,
                "SO-UPG-C" + number, status, UUID.randomUUID(), "LPN-UPG-" + number, version,
                labelled ? Timestamp.from(ISSUED) : null, labelled ? PRINTER : null, labelled ? 8.6 : null,
                labelled ? 60 : null, labelled ? 40 : null, labelled ? 50 : null, labelled ? 24 : null,
                checked ? Timestamp.from(ISSUED) : null, checked ? PRINTER : null, verified,
                verified == null ? null : Timestamp.from(ISSUED), verified == null ? null : PRINTER);
    }

    private static void print(Connection db, UUID carton, int version, String reason) throws SQLException {
        RawSql.update(db, "INSERT INTO fulfillment.package_label_print (id, package_id, label_code, label_version, "
                + "printed_at, printed_by, kind, reason) SELECT gen_random_uuid(), id, label_code, ?, NOW(), ?, "
                + "'REPRINT', ? FROM fulfillment.package WHERE id = ?", version, PRINTER, reason, carton);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
