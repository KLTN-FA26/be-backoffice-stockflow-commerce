package com.stockflow.payment;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270402000300 on the real upgrade path (P8; kltn-docs 15 §4.5, §5.2, BR-39): every settlement written before that
 * made money refundable becomes one payable to its customer, no choice yet (a refund, TT-11) - the order's "phải hoàn"
 * is its payables from then on, and its refund records stay within them. A settlement that made nothing refundable
 * makes none; nothing existing changes. Rows are written with triggers off, as the other upgrade tests do; what the
 * new tables refuse is {@code tools/db/qa/99_payment_split_credit.sql}'s.
 */
class CustomerPayableMigrationUpgradeTest {

    private static final String MIGRATION = "20270402000300";

    @Test
    void aSettlementThatMadeMoneyRefundableBecomesItsPayable() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, newestBefore(postgres)).migrate();
            try (Connection db = connect(postgres)) {
                RawSql.update(db, "SET session_replication_role = replica");
                UUID customer = UUID.randomUUID();
                UUID order = UUID.randomUUID();
                UUID contract = UUID.randomUUID();
                // The payable's own keys are checked when the migration writes it: the customer and the order are real.
                RawSql.update(db, "INSERT INTO customer.customer (id, full_name, email, status, created_at) VALUES "
                        + "(?, 'Khách nâng cấp P8', ?, 'ACTIVE', now())", customer, "upg-p8-" + customer + "@example.com");
                RawSql.update(db, "INSERT INTO ordering.customer_order (id, order_number, request_id, status, "
                        + "total_amount, currency, placed_at, created_at, customer_id) VALUES (?, 'SO-UPG-P8', ?, "
                        + "'DRAFT', 5000, 'VND', now(), now(), ?)", order, UUID.randomUUID(), customer);
                UUID cancelled = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, "
                        + "order_number, contract_number, kind, source_id, currency, collected_amount, surplus_amount, "
                        + "refundable_amount, settled_at) VALUES (?, ?, ?, ?, 'SO-UPG-P8', 'HD-UPG-P8', "
                        + "'ORDER_CANCELLED', ?, 'VND', 1000, 1000, 1000, now())", cancelled, order, contract, customer,
                        order);
                UUID closed = UUID.randomUUID();
                RawSql.update(db, "INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, "
                        + "order_number, contract_number, kind, source_id, currency, collected_amount, closed_amount, "
                        + "reduced_amount, surplus_amount, refundable_amount, settled_at) VALUES (?, ?, ?, ?, "
                        + "'SO-UPG-P8', 'HD-UPG-P8', 'REMAINDER_CLOSED', ?, 'VND', 0, 500, 500, 0, 0, now())", closed,
                        order, contract, customer, UUID.randomUUID());
                RawSql.update(db, "SET session_replication_role = origin");

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, "SELECT source_kind || ' ' || amount::bigint || ' ' || "
                        + "coalesce(choice, '-') FROM payment.customer_payable WHERE settlement_id = ?", cancelled))
                        .as("the cancellation's refundable, payable, no choice yet").containsExactly("SETTLEMENT 1000 -");
                assertThat(RawSql.number(db, "SELECT count(*) FROM payment.customer_payable WHERE settlement_id = ?",
                        closed)).as("nothing refundable, nothing payable").isZero();
                assertThat(RawSql.number(db, "SELECT payment.order_refund_remaining(?)::bigint", order))
                        .as("the order still has it to refund").isEqualTo(1000L);
            }
        }
    }

    /** The newest migration before this one, whatever merged in between. */
    private static String newestBefore(PostgreSQLContainer<?> postgres) {
        MigrationVersion ours = MigrationVersion.fromVersion(MIGRATION);
        return Arrays.stream(flyway(postgres, MIGRATION).info().all())
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull)
                .filter(version -> version.compareTo(ours) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow()
                .getVersion();
    }

    private static Connection connect(PostgreSQLContainer<?> postgres) throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
