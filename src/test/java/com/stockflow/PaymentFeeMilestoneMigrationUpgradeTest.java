package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270131000200 on the real upgrade path (HOP-DONG-API-2 §C3.1): it re-creates three CHECKs of
 * {@code payment.installment} for the address change surcharge's fee item. Plan rows and fee items written before it
 * must pass the rewritten rules as they are, and the new rule must hold from then on: the surcharge's item is a fee item
 * a whole cancellation may cancel, a cancellation fee item still is not.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted. The rewritten functions are {@code tools/db/qa/99_address_change_fee_
 * milestone.sql}'s.</p>
 */
class PaymentFeeMilestoneMigrationUpgradeTest {

    private static final String BEFORE = "20270131000100";
    private static final String MIGRATION = "20270131000200";
    private static final String CUSTOMER = "00000000-0000-4000-8000-00000000a1c0";
    private static final String ORDER = "00000000-0000-4000-8000-00000000a1c1";
    private static final String CONTRACT = "00000000-0000-4000-8000-00000000a1c2";

    private static final String INSTALLMENT = "INSERT INTO payment.installment (id, contract_id, "
            + "contract_installment_id, order_id, customer_id, contract_number, order_number, seq, name, milestone, "
            + "amount, paid_amount, currency, due_days, reached_at, due_date, status) VALUES (gen_random_uuid(), "
            + "?::uuid, %s, ?::uuid, ?::uuid, 'HD-UPG-A1', 'SO-UPG-A1', ?, 'Row', ?, 1000000, 0, 'VND', 0, NOW(), "
            + "CURRENT_DATE, 'DUE')";

    @Test
    void feeItemsWrittenBeforeStayValidAndTheSurchargeIsTheOneFeeItemCancelled() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "SET session_replication_role = replica");
                RawSql.update(db, INSTALLMENT.formatted("gen_random_uuid()"), CONTRACT, ORDER, CUSTOMER, 1,
                        "ON_SIGNING");
                RawSql.update(db, INSTALLMENT.formatted("NULL"), CONTRACT, ORDER, CUSTOMER, 21, "CANCELLATION_FEE");
                RawSql.update(db, INSTALLMENT.formatted("NULL"), CONTRACT, ORDER, CUSTOMER, 22, "FAILED_TRIP_FEE");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.text(db, "SELECT character_maximum_length::text FROM information_schema.columns "
                        + "WHERE table_schema = 'payment' AND table_name = 'installment' AND column_name = 'milestone'"))
                        .as("ADDRESS_CHANGE_FEE is longer than the 16 the baseline gave").isEqualTo("32");
                assertThat(RawSql.texts(db, "SELECT conname || ':' || convalidated FROM pg_constraint WHERE conname IN "
                        + "('ck_installment_milestone', 'ck_installment_seq', 'ck_installment_fee_item') ORDER BY 1"))
                        .containsExactly("ck_installment_fee_item:true", "ck_installment_milestone:true",
                                "ck_installment_seq:true");
                assertThat(RawSql.texts(db, "SELECT seq || ':' || milestone || ':' || status FROM payment.installment "
                        + "ORDER BY seq")).as("nothing written before was moved")
                        .containsExactly("1:ON_SIGNING:DUE", "21:CANCELLATION_FEE:DUE", "22:FAILED_TRIP_FEE:DUE");

                RawSql.refusedBy(db, "ck_installment_seq", "the surcharge numbered inside the plan",
                        INSTALLMENT.formatted("NULL"), CONTRACT, ORDER, CUSTOMER, 2, "ADDRESS_CHANGE_FEE");
                RawSql.refusedBy(db, "ck_installment_fee_item", "the surcharge naming a plan row",
                        INSTALLMENT.formatted("gen_random_uuid()"), CONTRACT, ORDER, CUSTOMER, 23,
                        "ADDRESS_CHANGE_FEE");
                assertThat(RawSql.update(db, INSTALLMENT.formatted("NULL"), CONTRACT, ORDER, CUSTOMER, 23,
                        "ADDRESS_CHANGE_FEE")).isEqualTo(1);

                String cancel = "UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() "
                        + "WHERE seq = ?";
                assertThat(RawSql.update(db, cancel, 23)).as("a whole cancellation cancels the surcharge").isOne();
                RawSql.refusedBy(db, "ck_installment_fee_item", "a cancellation fee item cancelled", cancel, 21);
                RawSql.refusedBy(db, "ck_installment_fee_item", "a failed trip's fee item cancelled", cancel, 22);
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
