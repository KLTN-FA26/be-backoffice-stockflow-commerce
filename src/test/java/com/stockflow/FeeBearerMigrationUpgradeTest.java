package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270131000210 on the real upgrade path (HOP-DONG-API-2 §C7; D46, D50): it adds who bears a fee to the order, its
 * closures and the settlement, and re-creates {@code ck_order_settlement_fee_terms}. Settlements written before it - a
 * share, an agreed amount with its reason, no fee - must pass the rewritten rules as they are, keep no bearer and no
 * company amount, and the new rules must hold from then on.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted. The functions it rewrites are {@code tools/db/qa/99_fee_bearer.sql}'s.</p>
 */
class FeeBearerMigrationUpgradeTest {

    private static final String BEFORE = "20270131000200";
    private static final String MIGRATION = "20270131000210";
    private static final String CUSTOMER = "00000000-0000-4000-8000-00000000fb00";
    private static final String CONTRACT = "00000000-0000-4000-8000-00000000fb01";
    private static final String SHARE = "00000000-0000-4000-8000-00000000fb11";
    private static final String AGREED = "00000000-0000-4000-8000-00000000fb12";
    private static final String NONE = "00000000-0000-4000-8000-00000000fb13";
    private static final String LATER = "00000000-0000-4000-8000-00000000fb14";

    private static final String ORDER = "INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, "
            + "status, total_amount, currency, placed_at, created_at, cancellation_reason_code, cancellation_reason, "
            + "cancellation_retained_amount, cancellation_fee_amount, cancellation_fee_reason, cancellation_fee_detail, "
            + "printing_started_at) VALUES (?::uuid, ?, ?::uuid, gen_random_uuid(), 'CANCELLED', 2000000, 'VND', NOW(), "
            + "NOW(), 'CUSTOMER_REQUEST', 'CUSTOMER_REQUEST', 0, ?, ?, ?, NOW())";
    private static final String SETTLEMENT = "INSERT INTO payment.order_settlement (id, order_id, contract_id, "
            + "customer_id, order_number, contract_number, kind, source_id, currency, collected_amount, surplus_amount, "
            + "fee_amount, fee_percent, fee_reason, fee_detail, fee_covered_amount, refundable_amount, "
            + "fee_owed_amount, settled_at) VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?::uuid, ?, 'HD-UPG-FB', "
            + "'ORDER_CANCELLED', ?::uuid, 'VND', 1000000, 1000000, ?, ?, ?, ?, ?, ?, 0, NOW())";

    @Test
    void settlementsWrittenBeforeKeepNoBearerAndTheNewRulesHold() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, ORDER, SHARE, "SO-UPG-FB1", CUSTOMER, null, null, null);
                RawSql.update(db, ORDER, AGREED, "SO-UPG-FB2", CUSTOMER, new java.math.BigDecimal("300000"),
                        "Printed", "Agreed by phone");
                RawSql.update(db, ORDER, NONE, "SO-UPG-FB3", CUSTOMER, null, null, null);
                // A share of 10%, an agreed 300,000 with its reason, and no fee.
                RawSql.update(db, SETTLEMENT, SHARE, CONTRACT, CUSTOMER, "SO-UPG-FB1", SHARE,
                        new java.math.BigDecimal("100000"), new java.math.BigDecimal("10"), null, null,
                        new java.math.BigDecimal("100000"), new java.math.BigDecimal("900000"));
                RawSql.update(db, SETTLEMENT, AGREED, CONTRACT, CUSTOMER, "SO-UPG-FB2", AGREED,
                        new java.math.BigDecimal("300000"), null, "Printed", "Agreed by phone",
                        new java.math.BigDecimal("300000"), new java.math.BigDecimal("700000"));
                RawSql.update(db, SETTLEMENT, NONE, CONTRACT, CUSTOMER, "SO-UPG-FB3", NONE, java.math.BigDecimal.ZERO,
                        null, null, null, java.math.BigDecimal.ZERO, new java.math.BigDecimal("1000000"));
                RawSql.update(db, "INSERT INTO ordering.order_remainder_closure (id, order_id, closure_id, reason_code, "
                        + "closed_at) VALUES (gen_random_uuid(), ?::uuid, gen_random_uuid(), 'OUT_OF_STOCK', NOW())",
                        NONE);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT conname || ':' || convalidated FROM pg_constraint WHERE conname IN "
                        + "('ck_order_settlement_fee_bearer', 'ck_order_settlement_fee_terms', "
                        + "'ck_order_cancellation_fee_bearer', 'ck_order_remainder_closure_fee') ORDER BY 1"))
                        .containsExactly("ck_order_cancellation_fee_bearer:true",
                                "ck_order_remainder_closure_fee:true", "ck_order_settlement_fee_bearer:true",
                                "ck_order_settlement_fee_terms:true");
                assertThat(RawSql.texts(db, "SELECT order_number || ':' || coalesce(fee_bearer, '-') || ':' "
                        + "|| company_fee_amount::numeric(19, 0) || ':' || fee_amount::numeric(19, 0) "
                        + "FROM payment.order_settlement ORDER BY order_number"))
                        .as("no backfill: a fee settled before the bearer was recorded keeps none")
                        .containsExactly("SO-UPG-FB1:-:0:100000", "SO-UPG-FB2:-:0:300000", "SO-UPG-FB3:-:0:0");
                assertThat(RawSql.texts(db, "SELECT order_number || ':' || coalesce(cancellation_fee_bearer, '-') "
                        + "FROM ordering.customer_order WHERE customer_id = ?::uuid ORDER BY 1", CUSTOMER))
                        .containsExactly("SO-UPG-FB1:-", "SO-UPG-FB2:-", "SO-UPG-FB3:-");
                assertThat(RawSql.texts(db, "SELECT coalesce(fee_bearer, '-') || ':' || coalesce(fee_amount::text, "
                        + "'-') FROM ordering.order_remainder_closure")).containsExactly("-:-");

                // From now on: the company bears an agreed amount, kept apart from the customer's fee.
                String company = "INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, "
                        + "order_number, contract_number, kind, source_id, currency, collected_amount, surplus_amount, "
                        + "fee_amount, fee_reason, fee_detail, fee_covered_amount, refundable_amount, fee_owed_amount, "
                        + "settled_at, fee_bearer, company_fee_amount) VALUES (gen_random_uuid(), ?::uuid, ?::uuid, "
                        + "?::uuid, 'SO-UPG-FB4', 'HD-UPG-FB', 'ORDER_CANCELLED', ?::uuid, 'VND', 1000000, 1000000, "
                        + "%s, 'Printed', 'Company bears it', %s, %s, 0, NOW(), 'COMPANY', 200000)";
                RawSql.refusedBy(db, "ck_order_settlement_fee_bearer", "the company bearing a fee of the customer's",
                        company.formatted("200000", "200000", "800000"), LATER, CONTRACT, CUSTOMER, LATER);
                assertThat(RawSql.update(db, company.formatted("0", "0", "1000000"), LATER, CONTRACT, CUSTOMER, LATER))
                        .as("everything collected refundable, the company's amount beside it").isOne();
                RawSql.refusedBy(db, "ck_order_cancellation_fee_bearer", "the company bearing no agreed amount",
                        "UPDATE ordering.customer_order SET cancellation_fee_bearer = 'COMPANY' WHERE id = ?::uuid",
                        SHARE);
                assertThat(RawSql.update(db, "UPDATE ordering.customer_order SET cancellation_fee_bearer = 'COMPANY' "
                        + "WHERE id = ?::uuid", AGREED)).isOne();
                RawSql.update(db, "SET session_replication_role = origin");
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
