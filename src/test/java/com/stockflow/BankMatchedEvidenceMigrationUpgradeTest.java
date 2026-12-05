package com.stockflow;

import com.stockflow.common.id.Identifiers;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Repairs bank evidence from existing demo receipts on the deployed-schema upgrade path, and leaves money going out
 * (APPLIED to a refund record, receipt_id NULL) as it was.
 */
class BankMatchedEvidenceMigrationUpgradeTest {
    @Test
    void repairsSuccessfulMatchWithoutChangingMoney() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, "20270318005100").migrate();
            try (var db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                var id = Identifiers.newId();
                try (var insert = db.prepareStatement("""
                        INSERT INTO payment.bank_transaction(id, provider, provider_transaction_id, source, dedupe_key,
                            amount, transaction_at, received_at, raw, status, receipt_id, decided_at, created_at)
                        SELECT ?, 'SEPAY', ?, 'WEBHOOK', ?, r.amount, now(), now(), '{}'::jsonb, 'APPLIED', r.id, now(), now()
                          FROM payment.payment_receipt r
                         WHERE (SELECT count(DISTINCT installment_id) FROM payment.payment_receipt_line
                                 WHERE receipt_id = r.id) = 1
                         ORDER BY r.id LIMIT 1
                        """)) {
                    insert.setObject(1, id);
                    insert.setString(2, id.toString());
                    insert.setString(3, "REF:" + id);
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }
                // A refund paid back through the bank, matched to its refund record: APPLIED with receipt_id NULL. The
                // demo has no refund record, so one is written with the triggers off - only the migration is tested.
                var outgoing = Identifiers.newId();
                var refund = Identifiers.newId();
                try (var raw = db.createStatement()) {
                    raw.execute("SET session_replication_role = replica");
                }
                try (var insert = db.prepareStatement("""
                        INSERT INTO payment.refund_record(id, order_id, customer_id, order_number, amount, currency,
                            refunded_on, reference, status, recorded_by, recorded_at)
                        SELECT ?, i.order_id, i.customer_id, i.order_number, 1000, 'VND', current_date, 'FT-OUT-1',
                               'RECORDED', (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), now()
                          FROM payment.installment i ORDER BY i.id LIMIT 1
                        """)) {
                    insert.setObject(1, refund);
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }
                try (var insert = db.prepareStatement("""
                        INSERT INTO payment.bank_transaction(id, provider, provider_transaction_id, source, dedupe_key,
                            amount, transaction_at, received_at, raw, status, refund_record_id, direction, decided_at,
                            created_at)
                        VALUES (?, 'SEPAY', ?, 'WEBHOOK', ?, 1000, now(), now(), '{}'::jsonb, 'APPLIED', ?, 'OUT', now(),
                                now())
                        """)) {
                    insert.setObject(1, outgoing);
                    insert.setString(2, outgoing.toString());
                    insert.setString(3, "OUT:" + outgoing);
                    insert.setObject(4, refund);
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }
                try (var raw = db.createStatement()) {
                    raw.execute("SET session_replication_role = origin");
                }
                assertThat(flyway(postgres, "20270318005200").migrate().migrations)
                        .extracting(m -> m.version).containsExactly("20270318005200");
                try (var query = db.prepareStatement("""
                        SELECT b.customer_id = r.customer_id, b.installment_id = l.installment_id,
                               b.amount = r.amount, b.status
                          FROM payment.bank_transaction b
                          JOIN payment.payment_receipt r ON r.id = b.receipt_id
                          JOIN payment.payment_receipt_line l ON l.receipt_id = r.id WHERE b.id = ?
                        """)) {
                    query.setObject(1, id);
                    try (var result = query.executeQuery()) {
                        assertThat(result.next()).isTrue();
                        assertThat(result.getBoolean(1)).isTrue();
                        assertThat(result.getBoolean(2)).isTrue();
                        assertThat(result.getBoolean(3)).isTrue();
                        assertThat(result.getString(4)).isEqualTo("APPLIED");
                    }
                }
                // Money going out, APPLIED to a refund record with no receipt (V20270318004200): untouched.
                try (var query = db.prepareStatement(
                        "SELECT customer_id IS NULL, installment_id IS NULL, receipt_id IS NULL, version, status "
                                + "FROM payment.bank_transaction WHERE id = ?")) {
                    query.setObject(1, outgoing);
                    try (var result = query.executeQuery()) {
                        assertThat(result.next()).isTrue();
                        assertThat(result.getBoolean(1)).isTrue();
                        assertThat(result.getBoolean(2)).isTrue();
                        assertThat(result.getBoolean(3)).isTrue();
                        assertThat(result.getLong(4)).isZero();
                        assertThat(result.getString(5)).isEqualTo("APPLIED");
                    }
                }
            }
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> db, String target) {
        return Flyway.configure().dataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo").target(target).load();
    }
}
