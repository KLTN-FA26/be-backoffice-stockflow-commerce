package com.stockflow.customer;

import com.stockflow.common.security.DataScope;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.customer.api.ListCustomersQuery;
import com.stockflow.customer.internal.service.LeadService;
import com.stockflow.customer.internal.service.OwnerChangeRequestService;
import com.stockflow.customer.internal.service.PaymentSchedules;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision SORT-COL-0303 for the customer module: customers, leads, Sales-owner change requests and the payment
 * schedules awaiting approval (SORT-FIFO-0303: it was the oldest set first) come by the one changed last. The
 * {@code ORDER BY} each sends to the database is read ({@link SqlLog}); the rows' order is checked on the customer list
 * and on the schedule queue in {@code DefaultPaymentScheduleIntegrationTest}.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class CustomerListsDefaultOrderIntegrationTest {

    @Autowired CustomerService customers;
    @Autowired LeadService leads;
    @Autowired OwnerChangeRequestService ownerChangeRequests;
    @Autowired PaymentSchedules schedules;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /customers: changed last first; a sort the client asks for wins")
    void customerList() {
        SqlLog.assertUpdatedFirst("customer.customer", () -> asAdmin(() -> customers.list(new ListCustomersQuery(0, 20,
                null, null, null, null, null, null, null, null))));
        SqlLog.assertOrder("customer.customer", () -> asAdmin(() -> customers.list(new ListCustomersQuery(0, 20, null,
                null, "fullName,asc", null, null, null, null, null))), SqlLog.ascendingBy("full_name"));
    }

    @Test
    @DisplayName("GET /leads, GET /sales-owner-change-requests, GET /customers/payment-schedules: changed last first")
    void queues() {
        SqlLog.assertOrder("customer.lead", () -> asAdmin(() -> leads.list(null, null, 0, 20,
                DemoData.demoId("demo:no-such-viewer"))),
                Pattern.compile("coalesce\\(last_modified_at, created_at\\) desc, id desc"));
        SqlLog.assertOrder("customer.sales_owner_change_request", () -> asAdmin(() -> ownerChangeRequests.list(null, 0,
                20)), Pattern.compile("coalesce\\(last_modified_at, created_at\\) desc, id desc"));
        SqlLog.assertUpdatedFirst("customer.default_payment_schedule", () -> asAdmin(() -> schedules.queue(true, null, 0,
                20)));
        SqlLog.assertUpdatedFirst("customer.default_payment_schedule", () -> asAdmin(() -> schedules.queue(false, null,
                0, 20)));
        SqlLog.assertUpdatedFirst("customer.default_payment_schedule", () -> asAdmin(() -> schedules.queue(null, null,
                0, 20)));
        SqlLog.assertUpdatedFirst("customer.default_payment_schedule", () -> asAdmin(() -> schedules.queue(null,
                Set.of(DemoData.demoId("demo:no-such-customer")), 0, 20)));
    }

    private UUID customer(String name) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
                VALUES (?, ?, ?, 'ACTIVE', 0, NOW())""", id, name, "order-" + id + "@example.com"));
        return id;
    }

    @Test
    @DisplayName("customers: the one changed last first, a never-modified one by its creation, a tie by id; a sort asked "
            + "for wins")
    void customerListOrder() {
        String name = "Cong ty Thu Tu " + UUID.randomUUID().toString().substring(24).toUpperCase();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(customer(name + " " + i));
        }
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "customer.customer", ids);
        java.util.function.Function<String, List<UUID>> listed = sort -> WithCurrentUser.call(TestUsers.admin(),
                DataScope.ALL, () -> customers.list(new ListCustomersQuery(0, 50, name, null, sort, null, null, null,
                        null, null))).items().stream().map(CustomerSummary::customerId).toList();

        UpdatedOrderProbe.assertDefault(five, listed.apply(null));
        UpdatedOrderProbe.assertAscending(five, listed.apply("lastModifiedAt,asc"));
        assertThat(listed.apply("fullName,desc")).as("a sort asked for replaces the default")
                .containsExactlyElementsOf(ids.reversed());
        five.restore();
    }

    @Test
    @DisplayName("leads and Sales-owner change requests: the one changed last first, a never-modified one by its "
            + "creation, a tie by id")
    void leadAndRequestOrder() {
        UUID manager = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        List<UUID> leadIds = new ArrayList<>();
        List<UUID> requestIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID lead = Identifiers.newId();
            leadIds.add(lead);
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO customer.lead (id, company_name, tax_code, contact_name, contact_title, phone, email,
                                               province, interests, consent_at, status, submitted_at, version,
                                               created_at, created_by)
                    VALUES (?, 'Cong ty Moi', ?, 'Nguyen Van A', 'Giam doc', '+84912345678', ?, '79',
                            CAST(string_to_array('CUP', ',') AS varchar(32)[]), NOW(), 'NEW', NOW(), 0, NOW(), 'test')""",
                    lead, "03" + (10_000_000 + ThreadLocalRandom.current().nextInt(89_999_999)),
                    "lead-" + lead + "@example.com"));
            UUID customer = customer("Cong ty Yeu Cau " + i);
            UUID request = Identifiers.newId();
            requestIds.add(request);
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO customer.sales_owner_change_request (id, customer_id, requested_by, requested_at,
                            reason, note, status, version, created_at, created_by)
                    VALUES (?, ?, ?, NOW(), 'OTHER', 'test', 'PENDING', 0, NOW(), 'test')""", request, customer, manager));
        }
        var leadFive = UpdatedOrderProbe.arrange(jdbc, tx, "customer.lead", leadIds);
        var requestFive = UpdatedOrderProbe.arrange(jdbc, tx, "customer.sales_owner_change_request", requestIds);

        UpdatedOrderProbe.assertDefault(leadFive, leads.list(null, null, 0, 100, manager).items().stream()
                .map(LeadService.LeadRow::id).toList());
        UpdatedOrderProbe.assertDefault(requestFive, ownerChangeRequests.list(null, 0, 100).items().stream()
                .map(OwnerChangeRequestService.ManagerRow::id).toList());
        leadFive.restore();
        requestFive.restore();
        tx.executeWithoutResult(s -> {
            requestIds.forEach(id -> jdbc.update("DELETE FROM customer.sales_owner_change_request WHERE id = ?", id));
            leadIds.forEach(id -> jdbc.update("DELETE FROM customer.lead WHERE id = ?", id));
        });
    }
}
