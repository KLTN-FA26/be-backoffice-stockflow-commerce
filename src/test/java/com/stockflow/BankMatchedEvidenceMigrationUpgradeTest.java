package com.stockflow;

import com.stockflow.common.id.Identifiers;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/** Repairs bank evidence from existing demo receipts on the deployed-schema upgrade path. */
class BankMatchedEvidenceMigrationUpgradeTest {
    @Test
    void repairsSuccessfulMatchWithoutChangingMoney() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, "20270318000100").migrate();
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
                assertThat(flyway(postgres, "20270318000200").migrate().migrations)
                        .extracting(m -> m.version).containsExactly("20270318000200");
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
                try (var query = db.prepareStatement("SELECT count(*) FROM payment.bank_receipt_origin WHERE bank_transaction_id = ?")) {
                    query.setObject(1, id);
                    try (var result = query.executeQuery()) {
                        result.next();
                        assertThat(result.getInt(1)).isEqualTo(1);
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
