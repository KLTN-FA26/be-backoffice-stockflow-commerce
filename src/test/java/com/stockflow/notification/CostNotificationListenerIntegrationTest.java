package com.stockflow.notification;

import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.CostRequestDueSoon;
import com.stockflow.contracts.CostRequestOpened;
import com.stockflow.contracts.CostRequestOverdue;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetPublished;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cost notices end to end (B2.6): each event after commit, through the real staff directory, the role matrix and
 * the Sales audience the order module implements. Each notice reaches the right people only, a redelivered event tells
 * nobody twice, Sales never read a cost word, and the Sales Manager gets the daily digest but no notice per sheet.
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
    @DisplayName("A pricing request opened, due soon, overdue: the Accountant each time, the Sales Manager only when "
            + "overdue, Sales never; replayed, nothing doubles")
    void pricingRequestNotices() {
        UUID request = Identifiers.newId();
        Instant due = Instant.now().plus(Duration.ofHours(2));
        publish(new CostRequestOpened(request, "SKU-OPEN-01", customer, List.of(10, 40), due, "QUOTE_REQUEST"));
        Await.until("the Accountant is told", ASYNC, () -> cost(accountant) == 1);
        assertThat(costTitles(accountant).get(0)).startsWith("Cần nhập giá vốn SKU-OPEN-01 (10, 40 thùng)");

        publish(new CostRequestOpened(request, "SKU-OPEN-01", customer, List.of(10, 40), due, "QUOTE_REQUEST"));
        publish(new CostRequestDueSoon(request, "SKU-OPEN-01", customer, due));
        Await.until("the reminder", ASYNC, () -> cost(accountant) == 2);
        publish(new CostRequestOverdue(request, "SKU-OPEN-01", customer, due));
        publish(new CostRequestOverdue(request, "SKU-OPEN-01", customer, due));
        Await.until("the overdue notice", ASYNC, () -> cost(accountant) == 3
                && cost(manager) == 1);
        // A last event processed after the replays: once it is there, the replays have been seen.
        UUID sentinel = Identifiers.newId();
        publish(new CostRequestOpened(sentinel, "SKU-OPEN-02", customer, List.of(5), due, "SALES_ASK"));
        Await.until("the sentinel", ASYNC, () -> cost(accountant) == 4);

        assertThat(cost(manager)).isEqualTo(1);
        assertThat(costTitles(manager).get(0)).startsWith("Quá hạn nhập giá vốn SKU-OPEN-01");
        for (UUID nobody : List.of(sales, otherSales, coordinator)) {
            assertThat(cost(nobody)).as("messages of %s", nobody).isZero();
        }
        assertThat(jdbc.queryForList("SELECT dedupe_key FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'COST' ORDER BY dedupe_key", String.class, accountant)).containsExactlyInAnyOrder(
                "cost-request:" + request + ":opened", "cost-request:" + request + ":due-soon",
                "cost-request:" + request + ":overdue", "cost-request:" + sentinel + ":opened");
    }

    @Test
    @DisplayName("A sheet saved: the customer's salesperson reads \"Đã có giá\" with no cost word; a copy also tells "
            + "the Accountant; the Sales Manager is told of no sheet, not even of an unowned customer's")
    void sheetNotices() {
        UUID entered = Identifiers.newId();
        publish(sheet(entered, customer, "SKU-SHEET-01", "ENTERED", null));
        publish(sheet(entered, customer, "SKU-SHEET-01", "ENTERED", null));
        UUID copied = Identifiers.newId();
        publish(sheet(copied, customer, "SKU-SHEET-02", "COPIED_FROM_PARENT", "SKU-SHEET-01"));
        publish(sheet(Identifiers.newId(), unowned, "SKU-SHEET-03", "ENTERED", null));
        Await.until("Sales are told of both sheets and the Accountant of the copy", ASYNC,
                () -> cost(sales) == 2 && cost(accountant) == 1);
        UUID sentinel = Identifiers.newId();
        publish(sheet(sentinel, customer, "SKU-SHEET-04", "COPIED_FROM_PARENT", "SKU-SHEET-01"));
        Await.until("the sentinel", ASYNC, () -> cost(accountant) == 2);

        assertThat(cost(sales)).isEqualTo(3);
        assertThat(costTitles(sales)).allSatisfy(title -> {
            assertThat(title).startsWith("Đã có giá SKU-SHEET-0");
            assertThat(title.toLowerCase()).doesNotContain("giá vốn").doesNotContain("biên").doesNotContain("sàn");
        });
        assertThat(jdbc.queryForList("SELECT body FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'COST'",
                String.class, sales)).allSatisfy(body -> assertThat(body).isNull());
        assertThat(costTitles(accountant)).contains("Đã chép giá vốn từ SKU-SHEET-01 sang SKU-SHEET-02: xem lại "
                + "hoặc nhập bảng mới");
        Map<String, Object> copy = jdbc.queryForMap("SELECT link, dedupe_key FROM notification.user_notification "
                + "WHERE recipient_id = ? AND source_id = ?", accountant, copied.toString());
        assertThat(copy).containsEntry("link", "/admin/cost-sheets/" + copied)
                .containsEntry("dedupe_key", "cost-sheet:" + copied + ":copied");
        assertThat(cost(manager)).as("no notice per sheet for the Sales Manager").isZero();
        assertThat(cost(otherSales)).isZero();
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
        UUID sentinel = Identifiers.newId();
        publish(new CostRequestOpened(sentinel, "SKU-EXP-03", customer, List.of(5), Instant.now(), "SALES_ASK"));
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
        UUID sentinel = Identifiers.newId();
        publish(new CostRequestOverdue(sentinel, "SKU-DIG-03", customer, Instant.now()));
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

    private List<String> costTitles(UUID user) {
        return jdbc.queryForList("SELECT title FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'COST' ORDER BY created_at", String.class, user);
    }

    private void publish(Object event) {
        tx.executeWithoutResult(s -> publisher.publishEvent(event));
    }

    private static CostSheetPublished sheet(UUID id, UUID customerId, String sku, String origin, String sourceSku) {
        return new CostSheetPublished(id, sku, customerId, LocalDate.now().plusDays(30), origin, sourceSku, List.of(),
                false, null, Instant.now());
    }
}
