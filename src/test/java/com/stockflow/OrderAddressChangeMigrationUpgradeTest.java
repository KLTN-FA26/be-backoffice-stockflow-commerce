package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270131000310 on the real upgrade path (HOP-DONG-API-2 AC): the address changes recorded before it - every one of
 * them before signing, the only changes there were - survive the new CHECKs as {@code contract_signed = false} with no
 * consent, surcharge, VAT or fee item; a change after signing written without its consent is refused from then on.
 */
class OrderAddressChangeMigrationUpgradeTest {

    private static final String BEFORE = "20270131000300";
    private static final String MIGRATION = "20270131000310";

    @Test
    void oldChangesSurviveAsUnsignedAndNewOnesNeedTheirConsent() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID order = UUID.randomUUID();
            UUID old = UUID.randomUUID();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // A change as V20261204006110 wrote it; the order and the user are not the subject (FKs off).
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, """
                        INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name,
                            new_phone, new_line1, new_ward_code, new_ward_name, new_province_code, new_province_name,
                            new_country_code, changed_by, changed_at)
                        VALUES (?, ?, 'PICKING', 'Kho B', '0907654321', '9 Hai Ba Trung', '26737', 'Da Kao', '79',
                                'Ho Chi Minh', 'VN', ?, NOW())""", old, order, UUID.randomUUID());
                RawSql.update(db, "SET session_replication_role = DEFAULT");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT contract_signed::text FROM ordering.order_address_change WHERE id = ?",
                        old)).isEqualTo("false");
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM ordering.order_address_change
                         WHERE id = ? AND note IS NULL AND evidence_file_key IS NULL AND evidence_message_id IS NULL
                           AND surcharge IS NULL AND surcharge_tax_rate IS NULL AND surcharge_tax_amount IS NULL
                           AND fee_installment_id IS NULL""", old)).isOne();

                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.refusedBy(db, "ck_order_address_change_consent",
                        "a change after signing without its consent", """
                        INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name,
                            new_phone, new_line1, new_ward_code, new_ward_name, new_province_code, new_province_name,
                            new_country_code, changed_by, changed_at, contract_signed, surcharge)
                        VALUES (?, ?, 'PICKING', 'Kho C', '0901111222', '5 Pasteur', '26737', 'Da Kao', '79',
                                'Ho Chi Minh', 'VN', ?, NOW(), TRUE, 0)""", UUID.randomUUID(), order,
                        UUID.randomUUID());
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
