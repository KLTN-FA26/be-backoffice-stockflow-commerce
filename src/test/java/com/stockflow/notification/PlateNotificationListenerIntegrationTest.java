package com.stockflow.notification;

import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.PlateSetExpiring;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Khuôn sắp hết hạn lưu" end to end (B3.4): the event after commit, through the real staff directory, the role matrix
 * and the Sales audience the order module implements. The coordinator and the customer's salesperson are told, nobody
 * else; a redelivered event tells nobody twice; a new period of the same set is told again; Sales read no cost.
 */
@SecuredIntegrationTest
class PlateNotificationListenerIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);

    @Autowired ApplicationEventPublisher publisher;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @MockitoBean JwtDecoder decoder;

    private UUID coordinator;
    private UUID accountant;
    private UUID sales;
    private UUID otherSales;
    private UUID customer;

    @BeforeEach
    void setUp() {
        StaffFixtures fixtures = new StaffFixtures(jdbc, tx, entityManager);
        SalesOwners owners = new SalesOwners(context);
        coordinator = fixtures.staff("PRODUCTION_COORDINATOR");
        accountant = fixtures.staff("ACCOUNTANT");
        sales = owners.salesperson();
        otherSales = owners.salesperson();
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        owners.own(customer, sales);
    }

    @Test
    @DisplayName("The coordinator and the customer's salesperson, once per period: replayed nothing doubles, an "
            + "extended period is told again; nobody else; no cost in what Sales read")
    void coordinatorAndSalesOncePerPeriod() {
        UUID set = Identifiers.newId();
        LocalDate day = LocalDate.of(2031, 5, 2);
        LocalDate keepUntil = day.plusDays(30);
        PlateSetExpiring event = new PlateSetExpiring(set, List.of("SKU-PLATE-01"), customer, keepUntil, day);
        publish(event);
        publish(event);
        publish(new PlateSetExpiring(set, List.of("SKU-PLATE-01"), customer, keepUntil, day.plusDays(1)));
        Await.until("both are told", ASYNC, () -> plate(coordinator) == 1 && plate(sales) == 1);

        // A last event processed after the replays: once it is there, the replays have been seen.
        LocalDate extended = keepUntil.plusMonths(6);
        publish(new PlateSetExpiring(set, List.of("SKU-PLATE-01"), customer, extended, extended.minusDays(30)));
        Await.until("the new period is told", ASYNC, () -> plate(coordinator) == 2 && plate(sales) == 2);

        assertThat(jdbc.queryForList("SELECT dedupe_key FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'PLATE'", String.class, sales)).containsExactlyInAnyOrder(
                "plate-set-expiring:" + set + ":" + keepUntil + ":sales",
                "plate-set-expiring:" + set + ":" + extended + ":sales");
        assertThat(jdbc.queryForList("SELECT title FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'PLATE' ORDER BY created_at", String.class, sales)).first()
                .isEqualTo("Khuôn của SKU-PLATE-01 lưu đến 01/06/2031: nhắc khách đặt lại trước ngày này");
        assertThat(jdbc.queryForList("SELECT title FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'PLATE'", String.class, sales))
                .allSatisfy(title -> assertThat(title.toLowerCase()).doesNotContain("giá").doesNotContain("tiền")
                        .doesNotContain("chi phí"));
        assertThat(jdbc.queryForObject("SELECT link FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", String.class, coordinator,
                "plate-set-expiring:" + set + ":" + keepUntil + ":coordinator")).isEqualTo("/admin/plate-sets/" + set);
        for (UUID nobody : List.of(accountant, otherSales)) {
            assertThat(plate(nobody)).as("messages of %s", nobody).isZero();
        }
    }

    private long plate(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND category = 'PLATE'", Long.class, user);
    }

    private void publish(Object event) {
        tx.executeWithoutResult(s -> publisher.publishEvent(event));
    }
}
