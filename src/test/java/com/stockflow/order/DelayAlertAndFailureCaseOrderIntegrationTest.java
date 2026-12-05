package com.stockflow.order;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DelayAlertRepository;
import com.stockflow.order.internal.domain.DelayAlertType;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.service.DelayAlertService;
import com.stockflow.order.internal.service.DeliveryFailureService;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision SORT-CA-0303: a delay alert and a delivery failure case have a {@code last_modified_at}, written by every
 * update, and their lists come by {@code coalesce(last_modified_at, created_at | opened_at) DESC, id DESC} - so a case a
 * coordinator just handled is the first on the screen, and a row never modified comes where its creation puts it.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class DelayAlertAndFailureCaseOrderIntegrationTest {

    @Autowired DelayAlertService delayAlerts;
    @Autowired DelayAlertRepository alertRepository;
    @Autowired DeliveryFailureService deliveryFailures;
    @Autowired DeliveryFailureCases cases;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    /** Waits a moment on the clock, so that the stamp of what follows is later than every stamp before it. */
    private static void later() {
        Instant start = Instant.now();
        while (!Instant.now().isAfter(start.plusMillis(5))) {
            Thread.onSpinWait();
        }
    }

    // ------------------------------------------------------------------------------------------------ delay alerts

    /** {@code count} alerts PRODUCTION_LATE, each on a production order of the demo that has none open. */
    private List<UUID> openAlerts(int count) {
        List<java.util.Map<String, Object>> subjects = jdbc.queryForList("""
                SELECT p.id, p.sales_order_id FROM ordering.production_order p
                 WHERE NOT EXISTS (SELECT 1 FROM ordering.delay_alert a WHERE a.production_order_id = p.id
                                      AND a.closed_at IS NULL)
                 ORDER BY p.id LIMIT ?""", count);
        assertThat(subjects).as("production orders of the demo seed without an open alert").hasSize(count);
        List<UUID> ids = new ArrayList<>();
        for (var subject : subjects) {
            UUID id = Identifiers.newId();
            Boolean written = tx.execute(s -> alertRepository.open(new DelayAlert(id, DelayAlertType.PRODUCTION_LATE,
                    (UUID) subject.get("id"), null, (UUID) subject.get("sales_order_id"), Instant.now(), null)));
            assertThat(written).isTrue();
            ids.add(id);
            later();
        }
        return ids;
    }

    private List<UUID> listedAlerts() {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> delayAlerts.list(null, null, false, false, 0,
                100)).items().stream().map(row -> row.id()).toList();
    }

    @Test
    @DisplayName("delay alerts: the one changed last first, a never-modified one by its opening, a tie by id")
    void alertOrder() {
        List<UUID> ids = openAlerts(5);
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "ordering.delay_alert", "opened_at", "tg_delay_alert", ids);
        try {
            UpdatedOrderProbe.assertDefault(five, listedAlerts());
        } finally {
            five.restore();
            tx.executeWithoutResult(s -> ids.forEach(id -> jdbc.update("DELETE FROM ordering.delay_alert WHERE id = ?",
                    id)));
        }
    }

    @Test
    @DisplayName("delay alerts: an alert opened writes its stamp, and one that is closed rises above a newer one")
    void aClosedAlertRises() {
        List<UUID> ids = openAlerts(2);
        UUID older = ids.get(0);
        UUID newer = ids.get(1);
        try {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delay_alert WHERE id IN (?, ?) AND "
                    + "last_modified_at IS NOT NULL", Long.class, older, newer)).isEqualTo(2L);
            assertThat(listedAlerts().indexOf(newer)).isLessThan(listedAlerts().indexOf(older));

            later();
            Boolean closed = tx.execute(s -> alertRepository.close(older, Instant.now()));
            assertThat(closed).isTrue();

            assertThat(listedAlerts().indexOf(older)).as("closing is a change").isLessThan(listedAlerts().indexOf(newer));
        } finally {
            tx.executeWithoutResult(s -> ids.forEach(id -> jdbc.update("DELETE FROM ordering.delay_alert WHERE id = ?",
                    id)));
        }
    }

    // ---------------------------------------------------------------------------------------- delivery failure cases

    private UUID anOrder() {
        return jdbc.queryForObject("""
                SELECT o.id FROM ordering.customer_order o
                 WHERE EXISTS (SELECT 1 FROM ordering.order_line l WHERE l.order_id = o.id) ORDER BY o.id LIMIT 1""",
                UUID.class);
    }

    /**
     * A shipment of the order the carrier brought back, received on a closed return receipt at HCM, and its OPEN case: the
     * shipment, its fulfillment row and the receipt are other steps' rows, written as they leave them with the triggers
     * off (as {@code OrderWorkQueueFilterIntegrationTest} does).
     */
    private UUID openCase(UUID orderId, UUID owner) {
        UUID shipment = Identifiers.newId();
        UUID receipt = Identifiers.newId();
        UUID id = Identifiers.newId();
        String receiptNumber = "RR-CA-" + receipt.toString().substring(24).toUpperCase();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, outcome_at,
                                                         failure_reason)
                    VALUES (?, ?, 'RETURNED', 200, NOW(), NOW(), 'REFUSED')""", shipment, orderId);
            jdbc.update("""
                    INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity)
                    SELECT ?, l.id, 10 FROM ordering.order_line l WHERE l.order_id = ?""", shipment, orderId);
            jdbc.update("""
                    INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, created_at,
                                                      handed_over_at, outcome_at, whole_order_handover)
                    VALUES (?, ?, 'RETURNED', ?, ?, NOW(), NOW(), NOW(), NOW(), TRUE)""", shipment, orderId,
                    "CA-" + shipment.toString().substring(24), DemoData.WAREHOUSE_HCM);
            jdbc.update("""
                    INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at,
                        received_by, confirmed_at, confirmed_by, closed_at, receipt_type, customer_order_id,
                        return_shipment_id, quarantine_location_id)
                    VALUES (?, ?, ?, 'CLOSED', NOW(), ?, NOW(), ?, NOW(), 'RETURN', ?, ?,
                            (SELECT id FROM warehouse.storage_location WHERE location_code = 'HCM-QC01'))""",
                    receipt, receiptNumber, DemoData.WAREHOUSE_HCM, owner, owner, orderId, shipment);
            jdbc.update("""
                    INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, receipt_number,
                        warehouse_id, failure_reason, status, opened_at, goods_back_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'REFUSED', 'OPEN', NOW(), NOW())""", id, orderId, shipment, receipt,
                    receiptNumber, DemoData.WAREHOUSE_HCM);
        });
        return id;
    }

    private List<UUID> listedCases() {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> deliveryFailures.list(null, 200)).stream()
                .map(view -> view.failure().id()).toList();
    }

    @Test
    @DisplayName("delivery failure cases: the one changed last first, a never-modified one by its creation, a tie by id")
    void caseOrder() {
        UUID owner = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID order = anOrder();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(openCase(order, owner));
        }
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "ordering.delivery_failure_case", ids);
        try {
            UpdatedOrderProbe.assertDefault(five, listedCases());
        } finally {
            five.restore();
        }
    }

    @Test
    @DisplayName("delivery failure cases: an older one that Sales handles rises above a newer one, and the update writes "
            + "the stamp and who made it")
    void aHandledCaseRises() {
        UUID owner = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID order = anOrder();
        UUID older = openCase(order, owner);
        later();
        UUID newer = openCase(order, owner);
        List<UUID> before = listedCases();
        assertThat(before.indexOf(newer)).as("a new case is on top").isLessThan(before.indexOf(older));

        later();
        tx.executeWithoutResult(s -> {
            var handled = cases.find(older).orElseThrow();
            handled.cancel("Khach khong nhan nua", DeliveryFailureReason.REFUSED, owner, Instant.now());
            cases.save(handled);
        });

        List<UUID> after = listedCases();
        assertThat(after.indexOf(older)).as("handling a case is a change").isLessThan(after.indexOf(newer));
        assertThat(jdbc.queryForMap("SELECT last_modified_at, last_modified_by FROM ordering.delivery_failure_case "
                + "WHERE id = ?", older)).as("the update wrote the stamp and who made it").doesNotContainValue(null);
    }

    @Test
    @DisplayName("WF-05 (SORT-COL-0303): cartons a later receipt brings to a case raise it, though no column of its own "
            + "row moves; the screen's filters (status, the customer's) keep the same order")
    void aLaterReceiptRaisesTheCase() {
        UUID owner = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID order = anOrder();
        UUID older = openCase(order, owner);
        later();
        UUID newer = openCase(order, owner);
        assertThat(listedCases().indexOf(newer)).as("a new case is on top").isLessThan(listedCases().indexOf(older));

        later();
        int added = tx.execute(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            return cases.appendCartons(older, List.of(new com.stockflow.order.internal.domain.DeliveryFailureCase.Carton(
                    "LPN-LATE-" + older.toString().substring(24), "SKU-LATE", null, 5, null)));
        });
        assertThat(added).isEqualTo(1);
        assertThat(listedCases().indexOf(older)).as("a later receipt is a change").isLessThan(listedCases().indexOf(newer));
        later();
        added = tx.execute(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            return cases.appendCartons(older, List.of(new com.stockflow.order.internal.domain.DeliveryFailureCase.Carton(
                    "LPN-LATE-" + older.toString().substring(24), "SKU-LATE", null, 5, null)));
        });
        assertThat(added).as("the same carton again adds nothing").isZero();

        UUID customer = jdbc.queryForObject("SELECT customer_id FROM ordering.customer_order WHERE id = ?", UUID.class,
                order);
        for (var status : new com.stockflow.order.internal.domain.DeliveryFailureCase.Status[]{null,
                com.stockflow.order.internal.domain.DeliveryFailureCase.Status.OPEN}) {
            List<UUID> mine = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> deliveryFailures.list(status,
                    null, java.util.Set.of(customer), 200)).stream().map(view -> view.failure().id()).toList();
            assertThat(mine.indexOf(older)).as("the customer's own cases, status " + status)
                    .isLessThan(mine.indexOf(newer));
        }
    }

    @Test
    @DisplayName("WF-05: cartons of a late receipt join a case that was terminated before it - the final case is not "
            + "written (the trigger refuses it), so the receipt is not rolled back")
    void aLateReceiptJoinsATerminatedCaseWithoutWritingIt() {
        UUID owner = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID order = anOrder();
        UUID terminated = openCase(order, owner);
        tx.executeWithoutResult(s -> {
            var handled = cases.find(terminated).orElseThrow();
            handled.cancel("Khach khong nhan nua", DeliveryFailureReason.REFUSED, owner, Instant.now());
            cases.save(handled);
        });
        Instant stamped = jdbc.queryForObject("SELECT last_modified_at FROM ordering.delivery_failure_case WHERE id = ?",
                java.sql.Timestamp.class, terminated).toInstant();

        later();
        int added = tx.execute(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            return cases.appendCartons(terminated, List.of(new com.stockflow.order.internal.domain.DeliveryFailureCase.Carton(
                    "LPN-FINAL-" + terminated.toString().substring(24), "SKU-LATE", null, 5, null)));
        });
        assertThat(added).as("the carton joins the terminated case").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT last_modified_at FROM ordering.delivery_failure_case WHERE id = ?",
                java.sql.Timestamp.class, terminated).toInstant()).as("a final case is not stamped").isEqualTo(stamped);
    }
}
