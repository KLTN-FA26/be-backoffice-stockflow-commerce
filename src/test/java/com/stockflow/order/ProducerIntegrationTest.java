package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.service.ProducerService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 4A-1 against a real database (kltn-docs 17 §4.3; 00 §2.1, 2026-11-07): the producer catalogue the Production
 * Coordinator keeps, its codes once each, its edits at the version read, and the role and grants V20261108002600 seeds.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class ProducerIntegrationTest {

    @Autowired ProducerService producers;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private static String code() {
        return "IN-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private static Producer.Details email(String name, int days) {
        return new Producer.Details(name, "Chi Lan", "0901234567", "don@minhphat.vn", Producer.Channel.EMAIL, days,
                null);
    }

    private static ErrorCode errorCode(Throwable thrown) {
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("registered, read back, listed by its name or code; one code once (PRODUCER_CODE_TAKEN)")
    void registerAndFind() {
        String code = code();
        Producer saved = producers.register(code.toLowerCase(Locale.ROOT), email("Xuong in Minh Phat", 10));

        assertThat(producers.get(saved.id()).code()).isEqualTo(code);
        assertThat(producers.list(code, null, 0, 20, null).items()).extracting(Producer::id).containsExactly(saved.id());
        assertThat(producers.list("minh phat", Producer.Status.ACTIVE, 0, 50, null).items()).extracting(Producer::id)
                .contains(saved.id());
        assertThatThrownBy(() -> producers.register(code, email("Another", 10))).extracting(
                ProducerIntegrationTest::errorCode).isEqualTo(ErrorCode.PRODUCER_CODE_TAKEN);
        assertThatThrownBy(() -> producers.get(UUID.randomUUID())).extracting(ProducerIntegrationTest::errorCode)
                .isEqualTo(ErrorCode.PRODUCER_NOT_FOUND);
    }

    @Test
    @DisplayName("edited at the version read; a stale version is refused; taken out of use, it is INACTIVE")
    void editAndDeactivate() {
        Producer saved = producers.register(code(), email("Xuong A", 14));
        Producer edited = producers.update(saved.id(), saved.version(), new Producer.Details("Xuong A moi", null, null,
                null, Producer.Channel.PDF, 30, "giao tan kho"), Producer.Status.INACTIVE, null);

        assertThat(edited.name()).isEqualTo("Xuong A moi");
        assertThat(edited.channel()).isEqualTo(Producer.Channel.PDF);
        assertThat(edited.standardLeadDays()).isEqualTo(30);
        assertThat(edited.status()).isEqualTo(Producer.Status.INACTIVE);
        assertThat(producers.list(saved.code(), Producer.Status.ACTIVE, 0, 20, null).items()).isEmpty();
        assertThatThrownBy(() -> producers.update(saved.id(), saved.version(), email("Late", 14), null, null))
                .extracting(ProducerIntegrationTest::errorCode).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
    }

    @Test
    @DisplayName("the database holds the same rules: e-mail orders need an address, the lead time 1-365, a code once")
    void databaseRules() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.producer (id, code, name, channel, standard_lead_days)
                VALUES (gen_random_uuid(), ?, 'No address', 'EMAIL', 14)""", code())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_producer_email");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.producer (id, code, name, channel, standard_lead_days)
                VALUES (gen_random_uuid(), ?, 'Slow', 'PDF', 400)""", code())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_producer_lead_days");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.producer (id, code, name, channel, standard_lead_days)
                VALUES (gen_random_uuid(), 'lower', 'Lower', 'PDF', 14)""")))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_producer_code");
    }

    @Test
    @DisplayName("19/12: an address and its Goong point stored and read back; a new address replaces the point")
    void addressWithItsPoint() {
        Producer saved = producers.register(code(), email("Xuong Amata", 10), null, null,
                "Lo C5, KCN Amata, Dong Nai", new BigDecimal("10.957"), new BigDecimal("106.874"));
        Producer read = producers.get(saved.id());
        assertThat(read.latitude()).isEqualByComparingTo("10.957");
        assertThat(read.longitude()).isEqualByComparingTo("106.874");

        Producer moved = producers.update(saved.id(), read.version(), email("Xuong Amata", 10), null, null, null,
                "Lo B2, KCN Tan Tao", new BigDecimal("10.7536785"), new BigDecimal("106.5904"));
        assertThat(producers.get(moved.id()).latitude()).as("numeric(9,6)").isEqualTo(new BigDecimal("10.753679"));

        Producer kept = producers.update(saved.id(), moved.version(), email("Xuong Amata 2", 10), null, null, null,
                null, null, null);
        assertThat(kept.address()).as("no address sent keeps the address and its point").isEqualTo("Lo B2, KCN Tan Tao");
        assertThat(kept.longitude()).isEqualByComparingTo("106.5904");
    }

    @Test
    @DisplayName("the database holds the point's rules: both or neither, in range, only with an address")
    void databasePointRules() {
        for (var refused : java.util.Map.of(
                "ck_producer_coordinates_pair", "'Somewhere', 10.9, NULL",
                "ck_producer_coordinates_range", "'Somewhere', 91, 106",
                "ck_producer_coordinates_address", "NULL, 10.9, 106.8").entrySet()) {
            assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO ordering.producer (id, code, name, channel, standard_lead_days, address, latitude,
                                                   longitude)
                    VALUES (gen_random_uuid(), ?, 'Point', 'PDF', 14, %s)""".formatted(refused.getValue()), code())))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining(refused.getKey());
        }
    }

    @Test
    @DisplayName("00 §2.1 (2026-11-07): the Production Coordinator keeps the catalogue; the others read it")
    void roleAndGrants() {
        assertThat(jdbc.queryForObject("SELECT data_scope FROM identity.app_role WHERE code = 'PRODUCTION_COORDINATOR'",
                String.class)).isEqualTo("ALL");
        assertThat(jdbc.queryForList("""
                SELECT p.action FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = 'PRODUCTION_COORDINATOR' AND p.resource = 'sales-producers' ORDER BY 1""",
                String.class)).containsExactly("CREATE", "READ", "UPDATE", "VIEW_PAGE");
        assertThat(jdbc.queryForList("""
                SELECT r.code FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code = 'sales-producers:UPDATE' ORDER BY 1""", String.class))
                .containsExactly("PRODUCTION_COORDINATOR", "SYSTEM_ADMIN");
        assertThat(jdbc.queryForList("""
                SELECT r.code FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code = 'address-suggestions:READ' ORDER BY 1""", String.class))
                .as("19/12, V20270421009500: the producer form picks its address from Goong suggestions")
                .containsExactly("CUSTOMER", "PRODUCTION_COORDINATOR", "SALES_MANAGER", "SALES_STAFF", "SYSTEM_ADMIN",
                        "WAREHOUSE_MANAGER");
    }
}
