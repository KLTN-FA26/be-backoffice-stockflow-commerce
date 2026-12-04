package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The delivery address migration of project quote requests ({@code design_quote_request_address}, flow audit
 * 2026-12-03 §3) over requests written before it: each request takes no address and the zero key - every open one was
 * its project's only open request, so the new unique index holds -, a second open request of the same project is
 * refused unless it names an address, and the request named by an address keeps it.
 */
class DesignQuoteRequestAddressMigrationUpgradeTest {

    private static final String BEFORE = versionOf("ordering_quote_withdrawal");
    private static final String MIGRATION = versionOf("design_quote_request_address");
    private static final String ZERO = "00000000-0000-0000-0000-000000000000";

    private static String versionOf(String description) {
        try {
            var found = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__" + description + ".sql");
            if (found.length != 1) {
                throw new IllegalStateException(found.length + " migrations named " + description);
            }
            String name = java.util.Objects.requireNonNull(found[0].getFilename());
            return name.substring(1, name.indexOf("__"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void theRequestsOpenTodayTakeTheZeroKeyAndOneMoreNeedsAnAddress() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                String customer = RawSql.text(db, "SELECT id::text FROM customer.customer ORDER BY id LIMIT 1");
                String user = RawSql.text(db, "SELECT id::text FROM identity.app_user ORDER BY id LIMIT 1");
                RawSql.update(db, """
                        INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                        VALUES (md5('qra:project')::uuid, ?::uuid, ?::uuid, 'Du an nang cap', 'ACTIVE', NOW())""",
                        customer, user);
                String request = """
                        INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version,
                                                                         created_at, status, closed_at, closed_by)
                        VALUES (md5(?)::uuid, md5('qra:project')::uuid, ?::uuid, 0, NOW(), ?,
                                CASE WHEN ? = 'CLOSED' THEN NOW() END, CASE WHEN ? = 'CLOSED' THEN ?::uuid END)""";
                RawSql.update(db, request, "qra:open", user, "OPEN", "OPEN", "OPEN", user);
                RawSql.update(db, request, "qra:closed", user, "CLOSED", "CLOSED", "CLOSED", user);

                var result = flyway(postgres, MIGRATION).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(MIGRATION);

                assertThat(RawSql.texts(db, """
                        SELECT status || ':' || COALESCE(delivery_address_id::text, '-') || ':' || address_key
                          FROM design.design_project_quote_request WHERE project_id = md5('qra:project')::uuid
                         ORDER BY status DESC"""))
                        .containsExactly("OPEN:-:" + ZERO, "CLOSED:-:" + ZERO);
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_constraint WHERE conname IN "
                        + "('ck_design_project_quote_request_address_key', 'fk_design_project_quote_request_address') "
                        + "AND convalidated")).isEqualTo(2);

                RawSql.refusedBy(db, "uk_design_project_quote_request_open_address",
                        "a second open request of the project with no address",
                        request, "qra:second", user, "OPEN", "OPEN",
                        "OPEN", user);
                RawSql.update(db, """
                        INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward,
                                                      ward_code, province, province_code, is_default, created_at)
                        VALUES (md5('qra:site')::uuid, ?::uuid, 'SHIPPING', 'Nguyen Van An', '0901234567', '1 Le Loi',
                                'Phuong Ben Nghe', '26734', 'TP HCM', '79', false, NOW())""", customer);
                assertThat(RawSql.update(db, """
                        INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version,
                                                                         created_at, delivery_address_id, address_key)
                        VALUES (md5('qra:site-request')::uuid, md5('qra:project')::uuid, ?::uuid, 0, NOW(),
                                md5('qra:site')::uuid, md5('qra:site')::uuid)""", user))
                        .as("another address: a request of its own").isEqualTo(1);
                RawSql.refusedBy(db, "tg_design_project_quote_request_address", "the old request given an address",
                        "UPDATE design.design_project_quote_request SET delivery_address_id = md5('qra:site')::uuid "
                                + "WHERE id = md5('qra:open')::uuid");
            }
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
