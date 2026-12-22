package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.QuoteExpiringSoon;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.notification.internal.service.RecordingEmailTransport;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.order.internal.service.QuoteExpiryReminderService;
import com.stockflow.order.internal.service.QuoteFollowUpService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesWorkHomeService;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DrawnQuotes;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PricingRequests;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.assertj.core.data.TemporalUnitOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Quote follow-up (plan ban-hang 2026-12-21) against a real PostgreSQL with every migration and the real event plumbing:
 * the reminder before expiry (A1), the notices at expiry (A2), the unanswered quote told to Sales (A3) and the Sales
 * work home (A4). Quotes are drawn and sent through the services; the only SQL writes are reference rows, and the
 * moment a quote was sent moved back to stand for days passing (its triggers off for that one update).
 */
@IntegrationTest
@Import({PostgresContainer.class, RecordedEvents.class})
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class QuoteFollowUpIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final int PER_CARTON = 10;
    /** The database keeps microseconds; a request built in memory carries the clock's nanoseconds on Linux. */
    private static final TemporalUnitOffset STORED_PRECISION = within(1, ChronoUnit.MILLIS);

    @Autowired DrawnQuotes drawnQuotes;
    @Autowired Quotes quotes;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired RecordedEvents.Recorder recorded;
    @Autowired ApplicationContext context;
    @Autowired QuoteExpiryReminderService expiryReminders;
    @Autowired QuoteFollowUpService followUps;
    @Autowired SalesWorkHomeService workHome;
    @Autowired PricingRequestRepository requestRows;
    @Autowired SkuCostSheetJpaRepository sheetRows;

    private CurrentUser sales;
    private UUID portalUser;
    private CurrentUser portal;
    private UUID customerId;
    private String sku;

    @BeforeEach
    void setUp() {
        sales = SalesOwners.caller(tx.execute(s -> ReferenceRows.user(entityManager)), Role.SALES_STAFF);
        portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Bao Bi B', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "buyer-" + customerId + "@example.com"));
        customers.addAddress(customerId, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Nguyen Van B",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
        SalesOwners owners = new SalesOwners(context);
        owners.grant(sales.userId(), "SALES_STAFF");
        owners.own(customerId, sales.userId());
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON).sku();
        recorded.clear();
    }

    // ------------------------------------------------------------------------------------- fixtures

    private Quotes.QuoteView sentQuote(Instant validUntil) {
        Quotes.QuoteView created = drawnQuotes.create(sales, customerId, new Quotes.Draft(validUntil,
                "Prices exclude VAT", List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(2,
                        new BigDecimal("3000")))))));
        return new SendableQuotes(quotes).send(sales, created.id(), created.version());
    }

    /** The quote was sent {@code ago}: its sending moved back, its freeze triggers off for this one update. */
    private void sentAgo(UUID quoteId, Duration ago) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.quote SET sent_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(Instant.now().minus(ago)), quoteId);
        });
    }

    private int revisionOf(UUID quoteId) {
        return jdbc.queryForObject("SELECT revision FROM ordering.quote WHERE id = ?", Integer.class, quoteId);
    }

    private long notices(UUID recipient, String dedupeKey) {
        return jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", Long.class, recipient, dedupeKey);
    }

    private void told(UUID recipient, String dedupeKey) {
        Await.until(dedupeKey + " posted to " + recipient, ASYNC, () -> notices(recipient, dedupeKey) == 1);
    }

    // ------------------------------------------------------------------------------------- tests

    @Test
    @DisplayName("A1: two days before its validity ends a quote sent days ago reminds the customer (bell and e-mail) "
            + "and its salesperson, once per revision whatever the runs")
    void expiryReminder() throws Exception {
        Quotes.QuoteView sent = sentQuote(Instant.now().plus(Duration.ofDays(2)));
        sentAgo(sent.id(), Duration.ofDays(2));
        int revision = revisionOf(sent.id());

        expiryReminders.remindDue(10_000);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_expiry_reminder WHERE quote_id = ? AND "
                + "revision = ?", Long.class, sent.id(), revision)).isEqualTo(1);
        assertThat(recorded.matching(QuoteExpiringSoon.class, e -> e.quoteId().equals(sent.id()))).singleElement()
                .satisfies(e -> {
                    assertThat(e.revision()).isEqualTo(revision);
                    assertThat(e.customerId()).isEqualTo(customerId);
                });
        told(portalUser, "customer-quote:" + sent.id() + ":expiring:r" + revision);
        told(sales.userId(), "quote:" + sent.id() + ":expiring:r" + revision);
        String mail = "customer-mail:document.quote-expiring:" + sent.id() + "@expiring-r" + revision;
        Await.until("the reminder e-mail is settled", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                + "notification.delivery_log WHERE operation_reference = ?", Long.class, mail) == 1);
        assertThat(context.getBean(RecordingEmailTransport.class).sentTo("buyer-" + customerId + "@example.com"))
                .as("the document mail is on unless configured").isNotEmpty();

        expiryReminders.remindDue(10_000);
        assertThat(recorded.matching(QuoteExpiringSoon.class, e -> e.quoteId().equals(sent.id())))
                .as("a second run finds it reminded").hasSize(1);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.quote_expiry_reminder SET reminded_at = reminded_at WHERE quote_id = ?", sent.id())))
                .as("append-only").hasMessageContaining("append-only");
    }

    @Test
    @DisplayName("A1: a quote sent less than a day ago, or valid beyond the lead, is not reminded")
    void notYet() {
        Quotes.QuoteView fresh = sentQuote(Instant.now().plus(Duration.ofDays(2)));
        Quotes.QuoteView far = sentQuote(Instant.now().plus(Duration.ofDays(10)));
        sentAgo(far.id(), Duration.ofDays(2));

        expiryReminders.remindDue(10_000);

        assertThat(recorded.matching(QuoteExpiringSoon.class,
                e -> e.quoteId().equals(fresh.id()) || e.quoteId().equals(far.id()))).isEmpty();
    }

    @Test
    @DisplayName("A2: the sweep expires a quote - the customer's bell and the salesperson's inbox are told after commit")
    void expiryNotices() throws Exception {
        Quotes.QuoteView sent = sentQuote(Instant.now().plusSeconds(3));
        Await.until("the validity passes", Duration.ofSeconds(10), () -> Instant.now().isAfter(sent.validUntil()));
        int revision = revisionOf(sent.id());

        assertThat(quotes.expireDue(10_000)).isPositive();

        told(portalUser, "customer-quote:" + sent.id() + ":expired:r" + revision);
        told(sales.userId(), "quote:" + sent.id() + ":expired:r" + revision);
        assertThat(jdbc.queryForObject("SELECT link FROM notification.user_notification WHERE recipient_id = ? AND "
                + "dedupe_key = ?", String.class, sales.userId(), "quote:" + sent.id() + ":expired:r" + revision))
                .isEqualTo("/admin/quotes/" + sent.id());
    }

    @Test
    @DisplayName("A3: unanswered for three days the salesperson is told once; at six, again with the Sales Managers")
    void unanswered() {
        UUID manager = new SalesOwners(context).account("SALES_MANAGER");
        Quotes.QuoteView sent = sentQuote(Instant.now().plus(Duration.ofDays(20)));
        int revision = revisionOf(sent.id());
        String first = "quote-unanswered:" + sent.id() + ":r" + revision;
        String second = "quote-unanswered-again:" + sent.id() + ":r" + revision;

        followUps.remindUnanswered();
        assertThat(notices(sales.userId(), first)).as("sent just now: nothing yet").isZero();

        sentAgo(sent.id(), Duration.ofDays(4));
        followUps.remindUnanswered();
        followUps.remindUnanswered();
        assertThat(notices(sales.userId(), first)).as("once, whatever the runs").isEqualTo(1);
        assertThat(notices(manager, second)).isZero();

        sentAgo(sent.id(), Duration.ofDays(7));
        followUps.remindUnanswered();
        assertThat(notices(sales.userId(), second)).isEqualTo(1);
        assertThat(notices(manager, second)).as("the Sales Managers too").isEqualTo(1);
        assertThat(notices(manager, first)).as("not the first notice").isZero();
    }

    @Test
    @DisplayName("A4: the work home - unanswered quotes with the oldest age, the requests waiting at routing and "
            + "costing with their holders, the waiting-since of the queues; only the caller's customers")
    void salesWorkHome() {
        Quotes.QuoteView old = sentQuote(Instant.now().plus(Duration.ofDays(20)));
        sentAgo(old.id(), Duration.ofDays(4));
        sentQuote(Instant.now().plus(Duration.ofDays(20)));
        Quotes.QuoteView asked = sentQuote(Instant.now().plus(Duration.ofDays(20)));
        quotes.requestChanges(portal, asked.id(), asked.version(), "cheaper please");
        PricingRequests requests = new PricingRequests(requestRows, sheetRows, tx, jdbc, entityManager);
        PricingRequest routing = requests.confirmed(customerId, sku);
        PricingRequest costing = requests.feasible(requests.confirmed(customerId, sku));

        SalesWorkHomeService.WorkHome home = workHome.of(sales);

        assertThat(home.unansweredQuotes().count()).isEqualTo(2);
        assertThat(home.unansweredQuotes().pastFollowUp()).isEqualTo(1);
        assertThat(home.unansweredQuotes().pastSecondFollowUp()).isZero();
        assertThat(home.unansweredQuotes().oldestAgeDays()).isEqualTo(4);
        assertThat(home.unansweredQuotes().followUpAfterDays()).isEqualTo(3);
        assertThat(home.pricingRequests()).extracting(SalesWorkHomeService.WaitingRequest::pricingRequestId)
                .containsExactlyInAnyOrder(routing.id(), costing.id());
        assertThat(home.pricingRequests()).filteredOn(r -> r.pricingRequestId().equals(routing.id())).singleElement()
                .satisfies(r -> {
                    assertThat(r.step()).isEqualTo(SalesWorkHomeService.Step.ROUTING);
                    assertThat(r.holderRole()).isEqualTo(SalesWorkHomeService.Holder.PRODUCTION_COORDINATOR);
                    assertThat(r.dueAt()).isCloseTo(routing.dueAt().orElseThrow(), STORED_PRECISION);
                    assertThat(r.customerName()).isEqualTo("Cong ty Bao Bi B");
                    assertThat(r.assigneeUserId()).isNull();
                    assertThat(r.overdue()).isFalse();
                });
        assertThat(home.pricingRequests()).filteredOn(r -> r.pricingRequestId().equals(costing.id())).singleElement()
                .satisfies(r -> {
                    assertThat(r.step()).isEqualTo(SalesWorkHomeService.Step.COSTING);
                    assertThat(r.holderRole()).isEqualTo(SalesWorkHomeService.Holder.ACCOUNTANT);
                    assertThat(r.dueAt()).isCloseTo(costing.dueAt().orElseThrow(), STORED_PRECISION);
                });
        assertThat(home.pricingRequestCount()).isEqualTo(2);
        assertThat(home.pricingRequestsTruncated()).isFalse();
        assertThat(home.queues()).extracting(SalesWorkHomeService.Queue::key).containsExactly(
                "quote-changes-requested", "quote-accepted", "contract-awaiting-customer", "contract-awaiting-company",
                "cancellations-pending", "deliveries-to-decide", "shortfalls-to-choose");
        assertThat(home.queues().getFirst()).satisfies(q -> {
            assertThat(q.count()).isEqualTo(1);
            assertThat(q.oldestSince()).isNotNull();
        });
        assertThat(home.queues().subList(1, home.queues().size())).allSatisfy(q -> {
            assertThat(q.count()).isZero();
            assertThat(q.oldestSince()).isNull();
        });

        CurrentUser stranger = SalesOwners.caller(new SalesOwners(context).salesperson(), Role.SALES_STAFF);
        SalesWorkHomeService.WorkHome empty = workHome.of(stranger);
        assertThat(empty.unansweredQuotes().count()).as("another salesperson's customers are not theirs").isZero();
        assertThat(empty.pricingRequests()).isEmpty();
        assertThat(empty.queues()).allSatisfy(q -> assertThat(q.count()).isZero());

        assertThatThrownBy(() -> workHome.of(portal)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    }
}
