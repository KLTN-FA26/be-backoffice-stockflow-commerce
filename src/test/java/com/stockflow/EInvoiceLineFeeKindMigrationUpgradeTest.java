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
 * V20270131000320 on the real upgrade path (HOP-DONG-API-2 §C3.2): the e-invoice fee lines written before it - a plate
 * fee, a shipping fee - are still valid under the re-created {@code ck_einvoice_line_subject}, the fee kind column takes
 * {@code ADDRESS_CHANGE_FEE}, and such a line names no SKU.
 */
class EInvoiceLineFeeKindMigrationUpgradeTest {

    private static final String BEFORE = "20270131000310";
    private static final String MIGRATION = "20270131000320";

    @Test
    void existingFeeLinesStayValidAndTheSurchargeNamesNoSku() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            UUID invoice = UUID.randomUUID();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                // A rest invoice with a plate fee and a shipping fee line, as the application wrote them; the order and
                // the customer are not the subject (triggers and FKs off).
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, """
                        INSERT INTO invoicing.einvoice (id, code, type, status, order_id, order_number, customer_id,
                            issue_date, issue_due_at, seller_name, seller_tax_code, seller_address, buyer_name,
                            buyer_tax_code, buyer_address, buyer_email, currency, payment_method, subtotal, tax_total,
                            grand_total, amount_in_words)
                        VALUES (?, 'EINV-UP-1', 'ORIGINAL', 'DRAFT', ?, 'SO-UP-1', ?, DATE '2026-12-01',
                                TIMESTAMPTZ '2026-12-02 17:00:00+00', 'CONG TY BAN', '0312345678', '1 Le Loi',
                                'CONG TY MUA', '0398765432', '12 Nguyen Hue', 'kt@mua.example.com', 'VND',
                                'BANK_TRANSFER', 800000, 64000, 864000, 'so tien bang chu')""",
                        invoice, UUID.randomUUID(), UUID.randomUUID());
                RawSql.update(db, """
                        INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, sku, item_name,
                            unit, quantity, unit_price, tax_rate, amount, tax_amount)
                        VALUES (?, ?, 1, 'FEE', 'PLATE_FEE', 'LY12-ACME-01', 'Phi khuon', 'Lan', 1, 500000, 8, 500000,
                                40000),
                               (?, ?, 2, 'FEE', 'SHIPPING_FEE', NULL, 'Phi van chuyen', 'Lan', 1, 300000, 8, 300000,
                                24000)""", UUID.randomUUID(), invoice, UUID.randomUUID(), invoice);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT fee_kind FROM invoicing.einvoice_line WHERE einvoice_id = ? "
                        + "ORDER BY line_no", invoice)).containsExactly("PLATE_FEE", "SHIPPING_FEE");
                assertThat(RawSql.number(db, """
                        SELECT character_maximum_length FROM information_schema.columns
                         WHERE table_schema = 'invoicing' AND table_name = 'einvoice_line'
                           AND column_name = 'fee_kind'""")).isEqualTo(32L);

                RawSql.refusedBy(db, "ck_einvoice_line_subject", "an address-change surcharge for an SKU", """
                        INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, sku, item_name,
                            unit, quantity, unit_price, tax_rate, amount, tax_amount)
                        VALUES (?, ?, 3, 'FEE', 'ADDRESS_CHANGE_FEE', 'LY12-ACME-01', 'Phu phi', 'Lan', 1, 100000, 8,
                                100000, 8000)""", UUID.randomUUID(), invoice);
                assertThat(RawSql.update(db, """
                        INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, sku, item_name,
                            unit, quantity, unit_price, tax_rate, amount, tax_amount)
                        VALUES (?, ?, 3, 'FEE', 'ADDRESS_CHANGE_FEE', NULL, 'Phu phi', 'Lan', 1, 100000, 8, 100000,
                                8000)""", UUID.randomUUID(), invoice)).isOne();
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
