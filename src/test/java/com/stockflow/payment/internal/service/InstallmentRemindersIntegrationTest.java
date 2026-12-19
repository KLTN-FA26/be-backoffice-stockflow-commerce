package com.stockflow.payment.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.customer.api.SaveCreditTermsCommand;
import com.stockflow.order.internal.service.CreditHoldService;
import com.stockflow.order.internal.service.CustomerOrders;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.ShippingAddressChanges;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentReminders;
import com.stockflow.support.Await;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real event delivery and constraints over the demo reference rows; no financial status is invented by SQL. */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.storefront-url=https://storefront.test",
        "stockflow.payment.bank-feed.enabled=true",
        "stockflow.payment.bank-feed.webhook.api-key=reminder-test-key"})
class InstallmentRemindersIntegrationTest {
    private static final Duration ASYNC = Duration.ofSeconds(20);
    @Autowired com.stockflow.order.internal.service.ShippingAddressChanges addressChanges;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired InstallmentService installments;
    @Autowired InstallmentBook book;
    @Autowired InstallmentReminders reminderBook;
    @Autowired InstallmentOrders installmentOrders;
    @Autowired ApplicationEventPublisher events;
    @Autowired PaymentService payments;
    @Autowired CreditHoldService credit;
    @Autowired BankTransactionService bank;
    @Autowired CustomerService customers;
    @Autowired OrderOperations operations;

    private ConfirmedOrders orders;
    private ConfirmedOrders.Line line;
    private UUID customer;
    private UUID account;

    @BeforeEach
    void customerAndCartons() {
        orders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(em));
        account = tx.execute(s -> ReferenceRows.user(em));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?",
                account, customer));
        customers.saveCreditTerms(new SaveCreditTermsCommand(customer, new BigDecimal("100000000"), 30,
                "reminder fixture", orders.accountant(), null));
        var sku = CustomerSkuRows.issue(jdbc, tx, em, customer, 50);
        line = ConfirmedOrders.Line.cartons(sku, 10, 40_000);
        assertThat(new StaffFixtures(jdbc, tx, em).hcm()).isEqualTo(DemoData.WAREHOUSE_HCM);
    }

    private static SalesContracts.Installment share(String milestone, String percent, Integer days) {
        return new SalesContracts.Installment("Payment", milestone, null, new BigDecimal(percent), days, null);
    }

    private ConfirmedOrders.Signed signed(List<SalesContracts.Installment> plan) {
        return orders.sign(orders.draft(customer, List.of(line)), plan);
    }

    private long notices(UUID id, String key) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND source_id = ? AND dedupe_key LIKE ?", Long.class, account, id.toString(), key);
    }

    private long cards(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE card_kind = 'PAYMENT_INFO' "
                + "AND card_payload ->> 'installmentId' = ?", Long.class, id.toString());
    }

    private long mails(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.delivery_log WHERE status = 'SENT' "
                + "AND operation_reference LIKE ?", Long.class, "customer-mail:payment.%:" + id + ":%");
    }

    @Test
    void signingNoticeAndEmailAreSentOnceOnReplay() {
        var signed = signed(List.of(share("ON_SIGNING", "100", 3)));
        UUID id = signed.seq(1);
        Await.until("due notice, card and mail", ASYNC,
                () -> notices(id, "payment:DUE:%") == 1 && cards(id) == 1 && mails(id) == 1);
        payments.announceDueAfterCreditApproval(signed.orderId());
        payments.announceDueAfterCreditApproval(signed.orderId());
        Await.until("replayed publication completed", ASYNC, () -> pendingReminderPublications() == 0);
        assertThat(notices(id, "payment:DUE:%")).isEqualTo(1);
        assertThat(cards(id)).isEqualTo(1);
        assertThat(mails(id)).isEqualTo(1);
    }

    @Test
    void eachKindIsClaimedOnceAndRemindsOnlyWhatRemains() {
        var signed = signed(List.of(share("ON_SIGNING", "100", 3)));
        UUID id = signed.seq(1);
        orders.pay(customer, id, new BigDecimal("100000"));
        var installment = book.find(id).orElseThrow();
        LocalDate date = installment.dueDate();
        for (int offset : new int[]{-3, 0, 1, 7}) {
            remindOn(date.plusDays(offset));
            remindOn(date.plusDays(offset));
        }
        // Signed today with three days to pay: the signing's "due" notice already said so, so the
        // "three days before" of the same morning is not claimed.
        assertThat(jdbc.queryForList("SELECT kind FROM payment.installment_reminder WHERE installment_id = ?",
                String.class, id)).containsExactlyInAnyOrder("ON_DATE", "ONE_DAY_OVERDUE", "SEVEN_DAYS_OVERDUE");
        Await.until("three reminders delivered", ASYNC, () -> notices(id, "payment:%") == 4);
        Await.until("responsible salesperson hears at one and seven days", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND source_id = ? "
                        + "AND (dedupe_key LIKE 'installment-overdue:%' OR dedupe_key LIKE 'payment:SEVEN_DAYS_OVERDUE:%')",
                Long.class, orders.sales().userId(), id.toString()) == 2);
        String body = jdbc.queryForObject("SELECT body FROM notification.user_notification WHERE recipient_id = ? "
                + "AND source_id = ? AND dedupe_key LIKE 'payment:SEVEN_DAYS_OVERDUE:%'", String.class,
                account, id.toString());
        assertThat(body).contains("19.900.000");
        orders.pay(customer, id, installment.outstanding());
        remindOn(date.plusDays(7));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.installment_reminder WHERE installment_id = ?",
                Long.class, id)).isEqualTo(3);
    }

    @Test
    void feeHasThreeDaysAndGetsACard() {
        // A real address change with a surcharge (the fee item must name the change that owes it).
        var order = orders.confirmed(customer, line);
        CurrentUser sales = orders.sales();
        UUID address = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Kho B", "0907654321", "9 Hai Ba Trung", null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null,
                false, null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, customer, order.orderId(), "CUSTOMER");
        Instant now = Instant.now();
        WithCurrentUser.call(sales, DataScope.ALL, () -> operations.changeShippingAddress(sales, order.orderId(),
                new ShippingAddressChanges.AddressChange(address, "Khach doi kho nhan", null, consent)));
        // Owner decision 18/12/2026: the surcharge is the Accountant's, entered after the change.
        UUID change = jdbc.queryForObject("SELECT id FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", UUID.class, order.orderId());
        WithCurrentUser.call(sales, DataScope.ALL, () -> addressChanges.enterSurcharge(order.orderId(), change,
                BigDecimal.valueOf(100_000), sales.userId()));
        UUID fee = jdbc.queryForObject("SELECT id FROM payment.installment WHERE order_id = ? "
                + "AND milestone = 'ADDRESS_CHANGE_FEE'", UUID.class, order.orderId());
        var i = book.find(fee).orElseThrow();
        assertThat(i.dueDays()).isEqualTo(3);
        assertThat(i.dueDate()).isEqualTo(LocalDate.ofInstant(now, ConfirmedOrders.VIETNAM).plusDays(3));
        Await.until("fee card and notice", ASYNC, () -> cards(fee) == 1 && notices(fee, "payment:DUE:%") == 1);
    }

    @Test
    void creditHeldSigningHasNoCardUntilApproval() {
        customers.saveCreditTerms(new SaveCreditTermsCommand(customer, new BigDecimal("1"), 30,
                "low credit", orders.accountant(), customers.creditTerms(customer).version()));
        var signed = orders.signedHeldForCredit(customer,
                List.of(share("ON_SIGNING", "30", 3), share("AFTER_DELIVERY", "70", 30)), line);
        UUID id = signed.seq(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE event_type IN (?, ?) "
                + "AND serialized_event LIKE ?", Long.class, "com.stockflow.contracts.InstallmentDue",
                InstallmentReminderDue.class.getName(), "%" + id + "%")).isZero();
        assertThat(cards(id)).isZero();
        assertThat(notices(id, "payment:DUE:%")).isZero();
        assertThat(installmentOrders.find(signed.orderId()).orElseThrow().creditHeld()).isTrue();
        remindOn(book.find(id).orElseThrow().dueDate().plusDays(7));
        Await.until("credit-held order still reminds Sales", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND source_id = ? "
                        + "AND dedupe_key LIKE 'payment:SEVEN_DAYS_OVERDUE:%'", Long.class,
                orders.sales().userId(), id.toString()) == 1);
        assertThat(notices(id, "payment:%")).isZero();
        assertThat(mails(id)).isZero();
        credit.approve(signed.orderId(), "approved for reminder fixture", orders.accountant());
        Await.until("approval releases the notice", ASYNC,
                () -> cards(id) == 1 && notices(id, "payment:DUE:%") == 1);
        assertThat(book.find(id).orElseThrow().dueDate()).isEqualTo(LocalDate.now(ConfirmedOrders.VIETNAM).plusDays(3));
    }

    @Test
    void beforeDeliveryAnchorNeverEntersCreditOverdue() {
        var signed = signed(List.of(share("BEFORE_DELIVERY", "100", null)));
        Instant released = Instant.now();
        installments.released(signed.orderId(), released);
        UUID id = signed.seq(1);
        LocalDate anchor = LocalDate.ofInstant(released, ConfirmedOrders.VIETNAM).plusDays(3);
        assertThat(jdbc.queryForObject("SELECT remind_from FROM payment.installment WHERE id = ?",
                LocalDate.class, id)).isEqualTo(anchor);
        remindOn(anchor.plusDays(7));
        Await.until("before-delivery reminder delivered", ASYNC,
                () -> notices(id, "payment:SEVEN_DAYS_OVERDUE:%") == 1);
        assertThat(book.find(id).orElseThrow().overdue(anchor.plusDays(7))).isFalse();
        assertThat(book.overdue(customer, anchor.plusDays(7)).amount()).isZero();
        assertThat(payments.creditPosition(customer).hasOverdue()).isFalse();
        assertThat(payments.dueBeforeHandover(signed.orderId(), null)).isPositive();
        assertThat(jdbc.queryForObject("SELECT due_date FROM payment.installment WHERE id = ?",
                LocalDate.class, id)).isNull();
    }

    @Test
    void reviewQueueNotifiesAccountingAndExposesOnlyCertainReferences() {
        var signed = signed(List.of(share("ON_SIGNING", "100", 3)));
        UUID accountant = new StaffFixtures(jdbc, tx, em).staff("ACCOUNTANT");
        String bankId = "review-" + Identifiers.newId();
        String json = """
                {"id":"%s","transferType":"in","transferAmount":21000000,
                 "transactionDate":"2026-12-05 10:00:00","content":"%s DOT1","referenceCode":"%s"}
                """.formatted(bankId, signed.contractNumber(), bankId);
        assertThat(bank.receiveWebhook(h -> "Authorization".equalsIgnoreCase(h) ? "Apikey reminder-test-key" : null,
                json.getBytes(StandardCharsets.UTF_8))).isEqualTo(BankTransactionService.WebhookAnswer.TAKEN);
        UUID transaction = jdbc.queryForObject("SELECT id FROM payment.bank_transaction WHERE provider_transaction_id = ?",
                UUID.class, bankId);
        Await.until("accounting is told", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND dedupe_key LIKE ?",
                Long.class, accountant, "bank-review:" + transaction + ":%") == 1);
        assertThat(installments.receivedUnderReview(List.of(signed.seq(1))).get(signed.seq(1)))
                .isEqualByComparingTo("21000000");
        assertThat(book.find(signed.seq(1)).orElseThrow().paidAmount()).isZero();
        bank.receiveWebhook(h -> "Authorization".equalsIgnoreCase(h) ? "Apikey reminder-test-key" : null,
                json.getBytes(StandardCharsets.UTF_8));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key LIKE ?", Long.class, accountant, "bank-review:" + transaction + ":%")).isEqualTo(1);
    }

    @Test
    void sentContractIsAlreadyVisibleAndProgressFollowsInstallments() {
        UUID orderId = orders.draft(customer, List.of(line));
        var sent = orders.send(orderId, List.of(share("ON_SIGNING", "100", 3)), 1);
        var portal = context.getBean(CustomerOrders.class);
        var query = new CustomerOrders.Query(0, 20, null, null, null, null, null);
        var card = portal.myOrders(customer, query).items().stream().filter(c -> c.orderId().equals(orderId))
                .findFirst().orElseThrow();
        assertThat(card.status().name()).isEqualTo("PENDING_CONTRACT");
        assertThat(card.contractStatus()).isEqualTo("SENT");
        assertThat(card.installmentsTotal()).isZero();
        var signed = orders.signSent(orderId, sent.version());
        var progress = payments.installmentProgress(List.of(orderId)).get(orderId);
        assertThat(progress.installmentsPaid()).isZero();
        assertThat(progress.installmentsTotal()).isEqualTo(1);
        assertThat(progress.nextDueAmount()).isEqualByComparingTo(signed.total());
        orders.pay(signed);
        progress = payments.installmentProgress(List.of(orderId)).get(orderId);
        assertThat(progress.installmentsPaid()).isEqualTo(1);
        assertThat(progress.nextDueAmount()).isNull();
    }

    private void remindOn(LocalDate day) {
        Clock clock = Clock.fixed(day.atTime(7, 0).atZone(ConfirmedOrders.VIETNAM).toInstant(), ConfirmedOrders.VIETNAM);
        var service = new InstallmentReminderService(reminderBook, book, installmentOrders, events, clock);
        tx.executeWithoutResult(s -> service.remind());
    }

    private long pendingReminderPublications() {
        return jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE completion_date IS NULL "
                + "AND event_type = ?", Long.class, InstallmentReminderDue.class.getName());
    }
}
