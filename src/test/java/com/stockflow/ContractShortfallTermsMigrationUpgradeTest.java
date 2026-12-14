package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270401000300 on the real upgrade path (delivery round P7b, data design P1a D4; GT-27): a contract signed before the
 * shortfall rule keeps no shortfall terms - it applies no threshold - and is not given them afterwards; a draft of the
 * day is signed after the rule and gets the standard ones, 7 days to choose and the failed-delivery fee clause.
 *
 * <p>The rows are written with triggers off ({@code session_replication_role = replica}): what is tested is the
 * migration on rows the old rules accepted, not how the application makes them.</p>
 */
class ContractShortfallTermsMigrationUpgradeTest {

    /** The migration before it on the chain. */
    private static final String BEFORE = "20270401000200";
    private static final String MIGRATION = "20270401000300";

    private static final String DRAFT = "00000000-0000-4000-8000-0000000d4c01";
    private static final String SIGNED = "00000000-0000-4000-8000-0000000d4c02";

    @Test
    void draftsGetTheStandardTermsSignedContractsNone() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).endsWith(MIGRATION);

                assertThat(RawSql.text(db, "SELECT shortfall_choice_days || ':' || failed_delivery_fee_clause "
                        + "FROM ordering.sales_contract WHERE id = ?::uuid", DRAFT)).as("a draft: the standard terms")
                        .isEqualTo("7:true");
                assertThat(RawSql.text(db, "SELECT coalesce(shortfall_choice_days::text, '-') || ':' "
                        + "|| coalesce(failed_delivery_fee_clause::text, '-') FROM ordering.sales_contract "
                        + "WHERE id = ?::uuid", SIGNED)).as("signed before the rule: none (GT-27)").isEqualTo("-:-");
                assertThat(RawSql.text(db, "SELECT tgenabled::text FROM pg_trigger WHERE tgname = "
                        + "'tg_sales_contract_terms_update'")).as("the terms check is on again").isEqualTo("O");
                RawSql.refusedBy(db, "written on a draft only", "a signed contract is not given them afterwards",
                        "UPDATE ordering.sales_contract SET shortfall_choice_days = 7, failed_delivery_fee_clause = TRUE "
                                + "WHERE id = ?::uuid", SIGNED);
                RawSql.refusedBy(db, "ck_sales_contract_shortfall_choice_days", "days to choose are 1 to 30",
                        "UPDATE ordering.sales_contract SET shortfall_choice_days = 31 WHERE id = ?::uuid", DRAFT);
            }
        }
    }

    private static void seed(Connection db) throws SQLException {
        RawSql.update(db, "SET session_replication_role = replica");
        String columns = "INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, "
                + "seller_tax_code, seller_address, seller_representative, seller_representative_title, buyer_name, "
                + "buyer_address, buyer_representative, buyer_representative_title, free_sample_rounds";
        RawSql.update(db, columns + ") VALUES (?::uuid, 'HD-UPG-D4-1', gen_random_uuid(), 'DRAFT', 'S', '0101', 'a', "
                + "'r', 't', 'B', 'b', 'r', 't', 0)", DRAFT);
        RawSql.update(db, columns + ", sent_at, sent_by, sent_document_key, signed_on, signed_at, signed_by, "
                + "signed_file_key, signed_file_name) VALUES (?::uuid, 'HD-UPG-D4-2', gen_random_uuid(), 'SIGNED', 'S', "
                + "'0101', 'a', 'r', 't', 'B', 'b', 'r', 't', 0, NOW(), gen_random_uuid(), 'k', CURRENT_DATE, NOW(), "
                + "gen_random_uuid(), 'f', 'f.pdf')", SIGNED);
        RawSql.update(db, "SET session_replication_role = origin");
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
