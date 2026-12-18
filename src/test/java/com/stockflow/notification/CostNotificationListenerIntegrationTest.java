package com.stockflow.notification;

import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetsExpiring;
import com.stockflow.support.Await;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cost sheet notices end to end (B2.6): each event after commit, through the real staff directory and the role
 * matrix. Each notice reaches the right people only, a redelivered event tells nobody twice, and the Sales Manager
 * gets the daily digest. A pricing request's costing has its own notices.
 */
@SecuredIntegrationTest
class CostNotificationListenerIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);

    @Autowired ApplicationEventPublisher publisher;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @MockitoBean JwtDecoder decoder;

    private StaffFixtures fixtures;
    private UUID accountant;
    private UUID manager;
    private UUID sales;
    private UUID otherSales;
    private UUID coordinator;
    private UUID customer;
    private UUID unowned;

    @BeforeEach
    void setUp() {
        fixtures = new StaffFixtures(jdbc, tx, entityManager);
        SalesOwners owners = new SalesOwners(context);
        accountant = fixtures.staff("ACCOUNTANT");
        manager = fixtures.staff("SALES_MANAGER");
        coordinator = fixtures.staff("PRODUCTION_COORDINATOR");
        sales = owners.salesperson();
        otherSales = owners.salesperson();
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        owners.own(customer, sales);
        unowned = tx.execute(s -> ReferenceRows.customer(entityManager));
    }

    @Test
    @DisplayName("Expiring sheets: one notice a day for the Accountant, replayed the same day nothing more; nobody "
            + "else")
    void expiringNotice() {
        LocalDate day = LocalDate.of(2026, 12, 15);
        CostSheetsExpiring event = new CostSheetsExpiring(day, List.of(
                new CostSheetsExpiring.Sheet(Identifiers.newId(), "SKU-EXP-01", customer, day.plusDays(3), false),
                new CostSheetsExpiring.Sheet(Identifiers.newId(), "SKU-EXP-02", customer, day.plusDays(5), true)));
        publish(event);
        publish(event);
        publish(new CostSheetsExpiring(day.plusDays(1), List.of()));
        Await.until("the Accountant is told", ASYNC, () -> cost(accountant) == 1);
        publish(new CostSheetsExpiring(day.plusDays(2), List.of(new CostSheetsExpiring.Sheet(Identifiers.newId(),
                "SKU-EXP-03", customer, day.plusDays(6), false))));
        Await.until("the sentinel", ASYNC, () -> cost(accountant) == 2);

        Map<String, Object> notice = jdbc.queryForMap("SELECT title, body FROM notification.user_notification "
                + "WHERE recipient_id = ? AND dedupe_key = ?", accountant, "cost-sheets-expiring:" + day);
        assertThat(notice.get("title")).isEqualTo("2 bảng giá vốn sắp hết hạn");
        assertThat((String) notice.get("body")).startsWith("SKU-EXP-02").contains("(đang dùng)");
        for (UUID nobody : List.of(manager, sales)) {
            assertThat(cost(nobody)).isZero();
        }
    }

    @Test
    @DisplayName("The daily digest: the Sales Manager only, once a day, \"Giữ như bảng trước?\" on the line whose "
            + "replaced sheet had its own band; an empty day sends nothing")
    void digestNotice() {
        LocalDate day = LocalDate.of(2026, 12, 15);
        CostSheetDigestDue event = new CostSheetDigestDue(day, List.of(
                new CostSheetDigestDue.Sheet(Identifiers.newId(), "SKU-DIG-01", customer, "ENTERED", true),
                new CostSheetDigestDue.Sheet(Identifiers.newId(), "SKU-DIG-02", customer, "EXTENDED", false)));
        publish(new CostSheetDigestDue(day.minusDays(1), List.of()));
        publish(event);
        publish(event);
        Await.until("the manager is told", ASYNC, () -> cost(manager) == 1);
        publish(new CostSheetDigestDue(day.plusDays(1), List.of(new CostSheetDigestDue.Sheet(Identifiers.newId(),
                "SKU-DIG-03", customer, "ENTERED", false))));
        Await.until("the sentinel", ASYNC, () -> cost(manager) == 2);

        Map<String, Object> digest = jdbc.queryForMap("SELECT title, body, link FROM notification.user_notification "
                + "WHERE recipient_id = ? AND dedupe_key = ?", manager, "cost-sheet-digest:" + day);
        assertThat((String) digest.get("title")).endsWith(": 2 bảng");
        assertThat(digest.get("body")).isEqualTo("SKU-DIG-01 (nhập mới) - Giữ như bảng trước?\nSKU-DIG-02 (gia hạn)");
        assertThat(digest.get("link")).isEqualTo("/admin/cost-sheets");
        assertThat(cost(sales)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key LIKE 'cost-sheet-digest:%'", Long.class, accountant)).isZero();
    }

    /** Cost notices of {@code user}: the fixtures also tell a salesperson a customer was given to them. */
    private long cost(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'COST'", Long.class, user);
    }

    private void publish(Object event) {
        tx.executeWithoutResult(s -> publisher.publishEvent(event));
    }
}
