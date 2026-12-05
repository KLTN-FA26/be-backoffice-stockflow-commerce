package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.contracts.OrderAmended;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
import com.stockflow.order.internal.service.QuoteSupplementService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Supplementary quotes end to end against the real database (flow audit 2026-12-03 §6, step 6): a converted quote's
 * order is changed - a line's cartons, a line removed, a SKU added - through a quote the customer accepts, while nobody
 * signed its contract. Accepting it amends the order and reopens its contract in one transaction (§6.4); the contract is
 * redone (one batch) or left stale and not sendable (several); nothing is signed or sent while one is open (§6.5); a
 * signed contract refuses one; cancelling the order cancels it; and the base quote still converts into its one order.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.provider=smtp", "stockflow.notification.email.customer.enabled=false"})
class QuoteSupplementIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired Quotes quotes;
    @Autowired QuoteSupplementService supplements;
    @Autowired QuoteShippingFeeEstimateService freightBudgets;
    @Autowired CustomerService customers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEvents events;
    @MockitoBean JavaMailSenderImpl mail;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired com.stockflow.order.internal.service.CustomerOrders customerOrders;
    @Autowired com.stockflow.order.internal.service.QuoteDocumentService quoteDocuments;
    @Autowired com.stockflow.order.internal.service.QuoteShippingEstimateService shippingEstimates;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customerId;
    private String cup;
    private String mug;
    private String bowl;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                    VALUES (?, ?, 'Cong ty BS', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                    customerId, portalUser, "bs-" + customerId + "@example.com");
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                        approved_at)
                    VALUES (?, ?, 100000000, 30, ?, NOW())""", Identifiers.newId(), customerId, accountant);
        });
        cup = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        mug = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        bowl = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        today = LocalDate.now(VIETNAM);
    }

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("owner rule (2026-12-05): a quote SENT with the vehicle budget before it went - its estimates BUDGET "
            + "rows only - is read, printed, accepted and converted with no estimate asked, to the same order and "
            + "contract as a quote sent since; its history still reads; a supplement of it is sent and applied")
    void aQuoteSentWithTheVehicleBudgetStillGoesThrough() {
        Quotes.QuoteView control = sentWithAShippingFee();
        Quotes.QuoteView legacy = sentWithAShippingFee();
        asSentBeforeTheBudgetWent(legacy.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_shipping_estimate WHERE quote_id = ? "
                + "AND method <> 'BUDGET'", Long.class, legacy.id())).as("only vehicle budget rows").isZero();

        // Read by Sales and the customer, its history and its PDF.
        Quotes.QuoteView staff = quotes.get(sales, legacy.id());
        assertThat(staff.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(staff.fees()).filteredOn(f -> f.kind() == FeeKind.SHIPPING_FEE).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("40000"));
        Quotes.QuoteView mine = quotes.get(portal, legacy.id());
        assertThat(mine.freight()).isNull();
        var history = asSales(() -> shippingEstimates.estimates(sales, legacy.id()));
        assertThat(history.sent()).singleElement().satisfies(s -> {
            assertThat(s.method()).isEqualTo("BUDGET");
            assertThat(s.shippingFee()).isEqualByComparingTo("40000");
            assertThat(s.lines()).hasSize(2);
            assertThat(s.surcharges()).hasSize(2);
        });
        assertThat(history.latestBudget()).as("a vehicle budget is not the estimate a send matches").isNull();
        assertThat(quoteDocuments.document(sales, legacy.id()).content()).isNotEmpty();
        assertThat(quoteDocuments.document(portal, legacy.id()).content()).isNotEmpty();

        // Accepted and converted as sent: no estimate asked, the same order and contract as the control's.
        UUID legacyOrder = convertedAsSent(legacy);
        UUID controlOrder = convertedAsSent(control);
        assertThat(orders.findById(legacyOrder).orElseThrow().total().amount())
                .isEqualByComparingTo(orders.findById(controlOrder).orElseThrow().total().amount());
        assertThat(feeLines(legacyOrder)).isEqualTo(feeLines(controlOrder)).containsEntry("SHIPPING_FEE",
                new BigDecimal("40000.0000"));
        assertThat(cartonsOf(legacyOrder)).isEqualTo(cartonsOf(controlOrder));
        assertThat(planOf(drawn(legacyOrder, oneBatch(legacyOrder)))).isEqualTo(planOf(drawn(controlOrder,
                oneBatch(controlOrder))));
        assertThat(quoteDocuments.document(sales, legacy.id()).content()).as("printed once converted").isNotEmpty();

        // A supplement of it: estimated and sent as any quote of today, applied to the order.
        Quotes.QuoteView opened = supplements.open(sales, legacy.id(), UUID.randomUUID(), null);
        assertThat(opened.quoteNumber()).isEqualTo(legacy.quoteNumber() + "-BS1");
        Quotes.QuoteView edited = quotes.edit(sales, opened.id(), opened.version(), supplementDraft(opened,
                List.of(new Quotes.Line(cup, 6, tiers(), false, null, BigDecimal.ZERO, null, lineOf(legacyOrder, cup))),
                List.of(), List.of()));
        assertThat(acceptedAsSent(edited).status()).isEqualTo(QuoteStatus.CONVERTED);
        assertThat(cartonsOf(legacyOrder)).containsEntry(cup, 6);
    }

    @Test
    @DisplayName("§6.2-§6.4: a supplement on a SENT contract - the cup's cartons changed, the mug removed, a bowl added; "
            + "nothing signed or sent while it is open; accepted, the order and its one-batch contract are amended "
            + "(revision 2, ended by the supplement), once; the base still converts into the same order")
    void amendsAnOrderWhoseContractWaits() {
        Quotes.QuoteView base = converted(Map.of(cup, 4, mug, 2));
        UUID orderId = base.convertedOrder().orderId();
        UUID cupLine = lineOf(orderId, cup);
        UUID mugLine = lineOf(orderId, mug);
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId,
                drawn(orderId, oneBatch(orderId)).version()));
        assertThat(status(orderId)).isEqualTo(OrderStatus.PENDING_CONTRACT);

        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        assertThat(opened.quoteNumber()).isEqualTo(base.quoteNumber() + "-BS1");
        assertThat(opened.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(opened.supplement().kind()).isEqualTo("SUPPLEMENT");
        assertThat(opened.supplement().amendsOrderId()).isEqualTo(orderId);
        assertThat(opened.supplement().lines()).extracting(Quotes.SupplementLine::role).containsOnly("KEEP");
        assertThat(supplements.open(sales, base.id(), UUID.randomUUID(), null).id())
                .as("§6.2: one open per order - the one open is returned").isEqualTo(opened.id());

        // §6.5: the contract waits for the supplement.
        assertThatThrownBy(() -> signed(orderId, sent)).extracting(QuoteSupplementIntegrationTest::code)
                .isEqualTo(ErrorCode.CONTRACT_SUPPLEMENT_OPEN);
        assertThatThrownBy(() -> quotes.send(sales, opened.id(), opened.version()))
                .as("nothing changed yet").extracting(QuoteSupplementIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_EMPTY);

        Quotes.QuoteView edited = quotes.edit(sales, opened.id(), opened.version(), supplementDraft(opened,
                List.of(new Quotes.Line(cup, 6, tiers(), false, null, BigDecimal.ZERO, null, cupLine),
                        new Quotes.Line(bowl, 3, tiers(), false, null, BigDecimal.ZERO, null, null)),
                List.of(mugLine), List.of(new Quotes.Fee(FeeKind.PLATE_FEE, bowl, new BigDecimal("400000")))));
        assertThat(edited.supplement().lines()).extracting(Quotes.SupplementLine::sku, Quotes.SupplementLine::role)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(cup, "CHANGE"),
                        org.assertj.core.groups.Tuple.tuple(bowl, "ADD"));
        assertThat(edited.supplement().removals()).singleElement()
                .satisfies(r -> assertThat(r.orderLineId()).isEqualTo(mugLine));
        assertThatThrownBy(() -> quotes.convert(sales, edited.id(), new Quotes.Conversion(edited.version(), null,
                null))).extracting(QuoteSupplementIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_NOT_CONVERTIBLE);

        Quotes.QuoteView accepted = acceptedAsSent(edited);
        assertThat(accepted.status()).as("applied in the acceptance: nothing to convert").isEqualTo(QuoteStatus.CONVERTED);
        assertThat(accepted.convertedOrder()).as("17 §5.2: the customer does not see a DRAFT order").isNull();
        assertThat(quotes.get(sales, edited.id()).convertedOrder().orderId()).isEqualTo(orderId);

        assertThat(status(orderId)).as("back to DRAFT, its contract to be sent again").isEqualTo(OrderStatus.DRAFT);
        // Audit C1: the customer had the order; its contract being redone does not make it vanish from the portal.
        assertThat(customerOrders.myOrder(customerId, orderId).statusGroup())
                .isEqualTo(com.stockflow.order.internal.service.CustomerOrders.StatusGroup.CONTRACT_UPDATING);
        assertThat(customerOrders.myOrders(customerId, new com.stockflow.order.internal.service.CustomerOrders.Query(0,
                20, null, null, null, null, null)).items()).extracting(c -> c.orderId()).contains(orderId);
        assertThat(customerOrders.myOrders(customerId, new com.stockflow.order.internal.service.CustomerOrders.Query(0,
                20, List.of(OrderStatus.DRAFT), null, null, null, null)).items()).extracting(c -> c.orderId())
                .contains(orderId);
        Map<String, Integer> lines = cartonsOf(orderId);
        assertThat(lines).containsExactlyInAnyOrderEntriesOf(Map.of(cup, 6, bowl, 3));
        assertThat(lineOf(orderId, cup)).as("a changed line keeps its id").isEqualTo(cupLine);
        assertThat(jdbc.queryForList("SELECT sku FROM ordering.order_fee_line WHERE order_id = ? AND kind = 'PLATE_FEE'",
                String.class, orderId)).as("the mug's plate fee goes with it").containsExactlyInAnyOrder(cup, bowl);

        SalesContracts.ContractView reopened = asSales(() -> contracts.get(orderId));
        assertThat(reopened.status()).isEqualTo("DRAFT");
        assertThat(reopened.revision()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT change_cause FROM ordering.sales_contract_revision WHERE contract_id = ? "
                + "AND revision = 1", String.class, reopened.id())).isEqualTo("SUPPLEMENT");
        assertThat(jdbc.queryForObject("SELECT content_stale_since IS NULL FROM ordering.sales_contract WHERE id = ?",
                Boolean.class, reopened.id())).as("one batch: redone by itself").isTrue();
        assertThat(reopened.deliverySchedule().getFirst().lines()).hasSize(2);
        BigDecimal total = orders.findById(orderId).orElseThrow().total().amount();
        assertThat(reopened.paymentPlan().stream().map(SalesContracts.InstallmentView::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).as("100% on signing, of the new total")
                .isEqualByComparingTo(total);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_amendment WHERE order_id = ?", Long.class,
                orderId)).isEqualTo(1);
        assertThat(events.stream(OrderAmended.class)).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(orderId);
            assertThat(e.supplementNumber()).isEqualTo(opened.quoteNumber());
            assertThat(e.contractRevision()).isEqualTo(2);
            assertThat(e.totalAfter()).isEqualByComparingTo(total);
        });

        // Accepted again (a second tab): the same supplement, nothing applied twice.
        assertThat(quotes.accept(portal, edited.id(), new Quotes.Acceptance(accepted.version(), Map.of())).status())
                .isEqualTo(QuoteStatus.CONVERTED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_amendment WHERE order_id = ?", Long.class,
                orderId)).isEqualTo(1);
        // The base quote's conversion retried: the same one order (uk_quote_converted_order is the standard quotes').
        Quotes.QuoteView again = quotes.get(sales, base.id());
        assertThat(quotes.convert(sales, base.id(), new Quotes.Conversion(again.version(), null, null))
                .convertedOrder().orderId()).isEqualTo(orderId);
        assertThat(quotes.get(sales, base.id()).supplement().amendments()).singleElement()
                .satisfies(a -> assertThat(a.quoteNumber()).isEqualTo(opened.quoteNumber()));

        // The amended contract is sent as any other, and the next supplement is the second.
        SalesContracts.ContractView resent = asSales(() -> contracts.send(sales, orderId, reopened.version()));
        assertThat(resent.status()).isEqualTo("SENT");
        assertThat(supplements.open(sales, base.id(), UUID.randomUUID(), null).quoteNumber())
                .isEqualTo(base.quoteNumber() + "-BS2");
    }

    @Test
    @DisplayName("§6.4: a contract of several batches is left stale - not sendable until Sales save it again")
    void aSeveralBatchContractIsLeftStale() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        UUID cupLine = lineOf(orderId, cup);
        SalesContracts.ContractView drafted = drawn(orderId, List.of(
                new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                        List.of(new SalesContracts.BatchLine(cupLine, 2))),
                new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                        List.of(new SalesContracts.BatchLine(cupLine, 2)))));

        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        Quotes.QuoteView edited = quotes.edit(sales, opened.id(), opened.version(), supplementDraft(opened,
                List.of(new Quotes.Line(bowl, 3, tiers(), false, null, BigDecimal.ZERO, null, null)), List.of(),
                List.of(new Quotes.Fee(FeeKind.PLATE_FEE, bowl, new BigDecimal("400000")))));
        assertThatThrownBy(() -> asSales(() -> contracts.send(sales, orderId, drafted.version())))
                .extracting(QuoteSupplementIntegrationTest::code).isEqualTo(ErrorCode.CONTRACT_SUPPLEMENT_OPEN);
        acceptedAsSent(edited);

        SalesContracts.ContractView stale = asSales(() -> contracts.get(orderId));
        assertThat(stale.status()).isEqualTo("DRAFT");
        assertThat(stale.revision()).as("a DRAFT is not reopened: its revision stays").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT content_stale_since IS NOT NULL FROM ordering.sales_contract "
                + "WHERE id = ?", Boolean.class, stale.id())).isTrue();
        assertThatThrownBy(() -> asSales(() -> contracts.send(sales, orderId, stale.version())))
                .satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.CONTRACT_CONTENT_STALE);
                    assertThat(((BusinessException) e).details().get("reasons")).as("the 100% plan was redone on "
                            + "the new total; only the schedule waits for Sales").asList()
                            .containsExactly("UNSCHEDULED_LINES");
                });

        UUID bowlLine = lineOf(orderId, bowl);
        SalesContracts.ContractView saved = asSales(() -> contracts.edit(sales, orderId, stale.version(),
                new SalesContracts.Draft(null, List.of(
                        new SalesContracts.Batch(today.plusDays(21), today.plusDays(23), List.of(
                                new SalesContracts.BatchLine(cupLine, 2), new SalesContracts.BatchLine(bowlLine, 3))),
                        new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                                List.of(new SalesContracts.BatchLine(cupLine, 2)))), onSigning())));
        assertThat(jdbc.queryForObject("SELECT content_stale_since IS NULL FROM ordering.sales_contract WHERE id = ?",
                Boolean.class, saved.id())).isTrue();
        assertThat(asSales(() -> contracts.send(sales, orderId, saved.version())).status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("§6.2: once the contract is signed the order takes no supplement - a change is a new order")
    void aSignedContractRefusesASupplement() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId,
                drawn(orderId, oneBatch(orderId)).version()));
        signed(orderId, sent);

        assertThatThrownBy(() -> supplements.open(sales, base.id(), UUID.randomUUID(), null)).satisfies(e -> {
            assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_NOT_ALLOWED);
            assertThat(((BusinessException) e).details().get("reason")).isEqualTo("CONTRACT_SIGNED");
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE base_quote_id = ?", Long.class,
                base.id())).isZero();
    }

    @Test
    @DisplayName("§6.4: a contract waiting for accounting's credit decision is taken back from it when the supplement "
            + "is accepted - the review closes WITHDRAWN")
    void aPendingCreditReviewIsWithdrawn() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        SalesContracts.ContractView drafted = drawn(orderId, oneBatch(orderId));
        UUID contractId = drafted.id();
        // Waiting for accounting, as a send with the customer overdue leaves it (Wf02SalesFlowIntegrationTest's DS-02b).
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE ordering.sales_contract SET credit_review = 'PENDING' WHERE id = ?", contractId);
            jdbc.update("""
                    INSERT INTO ordering.contract_credit_review (id, contract_id, contract_version, outcome,
                        check_outcome, credit_limit, exposure, after_delivery, overdue_amount, submitted_at,
                        submitted_by, version, created_at)
                    VALUES (?, ?, ?, 'PENDING', 'OVERDUE', 100000000, 0, 1000, 1000, NOW(), ?, 0, NOW())""",
                    Identifiers.newId(), contractId, drafted.version(), sales.userId());
        });

        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        acceptedAsSent(quotes.edit(sales, opened.id(), opened.version(), supplementDraft(opened, List.of(
                new Quotes.Line(cup, 5, tiers(), false, null, BigDecimal.ZERO, null, lineOf(orderId, cup))), List.of(),
                List.of())));

        assertThat(jdbc.queryForObject("SELECT credit_review FROM ordering.sales_contract WHERE id = ?",
                String.class, contractId)).isEqualTo("NONE");
        assertThat(jdbc.queryForObject("SELECT outcome FROM ordering.contract_credit_review WHERE contract_id = ?",
                String.class, contractId)).isEqualTo("WITHDRAWN");
        assertThat(cartonsOf(orderId)).containsEntry(cup, 5);
    }

    @Test
    @DisplayName("§6.5: cancelling the order cancels its open supplement after commit, saying why")
    void cancellingTheOrderCancelsItsSupplement() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);

        WithCurrentUser.run(sales, DataScope.ALL, () -> orders.cancel(orderId, new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "The customer no longer needs it", null, sales.userId())));

        Await.until("the supplement cancelled with its order", Duration.ofSeconds(20),
                () -> "CANCELLED".equals(jdbc.queryForObject("SELECT status FROM ordering.quote WHERE id = ?",
                        String.class, opened.id())));
        assertThat(jdbc.queryForObject("SELECT cancellation_reason FROM ordering.quote WHERE id = ?", String.class,
                opened.id())).contains(base.convertedOrder().orderNumber());
    }

    @Test
    @DisplayName("Audit round 2 Q1, item 8: a line whose only change is its carton surcharge is a CHANGE - accepted, the "
            + "order takes the surcharge and its fee line; a later supplement writing 0 removes it again")
    void aSurchargeOnlyChangeIsAChangeAndZeroRemovesIt() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        UUID cupLine = lineOf(orderId, cup);

        Quotes.QuoteView first = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        Quotes.QuoteView surcharged = quotes.edit(sales, first.id(), first.version(), supplementDraft(first,
                List.of(new Quotes.Line(cup, 4, tiers(), false, null, null, null, cupLine, new BigDecimal("5000"),
                        "Dong goi hai lop")), List.of(), List.of()));
        assertThat(surcharged.supplement().lines()).singleElement()
                .satisfies(line -> assertThat(line.role()).isEqualTo("CHANGE"));
        acceptedAsSent(surcharged);
        assertThat(jdbc.queryForObject("SELECT carton_surcharge_per_carton FROM ordering.order_line WHERE id = ?",
                BigDecimal.class, cupLine)).isEqualByComparingTo("5000");
        assertThat(jdbc.queryForObject("SELECT amount FROM ordering.order_fee_line WHERE order_id = ? "
                + "AND kind = 'CARTON_SURCHARGE'", BigDecimal.class, orderId)).isEqualByComparingTo("20000");

        Quotes.QuoteView second = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        Quotes.QuoteView removed = quotes.edit(sales, second.id(), second.version(), supplementDraft(second,
                List.of(new Quotes.Line(cup, 4, tiers(), false, null, null, null, cupLine, BigDecimal.ZERO, null)),
                List.of(), List.of()));
        assertThat(removed.supplement().lines()).singleElement()
                .satisfies(line -> assertThat(line.role()).isEqualTo("CHANGE"));
        acceptedAsSent(removed);
        assertThat(jdbc.queryForObject("SELECT carton_surcharge_per_carton FROM ordering.order_line WHERE id = ?",
                BigDecimal.class, cupLine)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.order_fee_line WHERE order_id = ? "
                + "AND kind = 'CARTON_SURCHARGE'", Long.class, orderId)).isZero();
    }

    @Test
    @DisplayName("Audit round 2 Q3: a supplement Sales have not sent does not name itself to the customer who signs - "
            + "CONTRACT_SUPPLEMENT_IN_PREPARATION, and the customer's salesperson is told once")
    void anUnsentSupplementBlocksSigningWithoutNamingIt() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId,
                drawn(orderId, oneBatch(orderId)).version()));
        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        com.stockflow.support.SalesOwners owners = new com.stockflow.support.SalesOwners(context);
        UUID owner = owners.salesperson();
        owners.own(customerId, owner);

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> contracts.customerSigned(customerId, portal.userId(), orderId, sent.version(),
                    null)).satisfies(e -> {
                        assertThat(code(e)).isEqualTo(ErrorCode.CONTRACT_SUPPLEMENT_IN_PREPARATION);
                        assertThat(((BusinessException) e).details()).doesNotContainKey("quoteNumber");
                        assertThat(e.getMessage()).doesNotContain(opened.quoteNumber());
                    });
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", Long.class, owner, "supplement-blocks-signing:" + opened.id()))
                .as("told once, in a transaction of its own").isEqualTo(1);
        assertThat(asSales(() -> contracts.get(orderId)).status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("Audit round 2 Q10: two supplements applied before the contract is sent again - the revision the first "
            + "ended names the first, not the second")
    void theRevisionNamesTheSupplementThatEndedIt() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        UUID cupLine = lineOf(orderId, cup);
        asSales(() -> contracts.send(sales, orderId, drawn(orderId, oneBatch(orderId)).version()));

        Quotes.QuoteView first = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        acceptedAsSent(quotes.edit(sales, first.id(), first.version(), supplementDraft(first, List.of(
                new Quotes.Line(cup, 5, tiers(), false, null, BigDecimal.ZERO, null, cupLine)), List.of(), List.of())));
        Quotes.QuoteView second = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        acceptedAsSent(quotes.edit(sales, second.id(), second.version(), supplementDraft(second, List.of(
                new Quotes.Line(cup, 6, tiers(), false, null, BigDecimal.ZERO, null, cupLine)), List.of(), List.of())));

        assertThat(asSales(() -> contracts.revisions(orderId))).filteredOn(r -> r.revision() == 1).singleElement()
                .satisfies(r -> {
                    assertThat(r.changeCause()).isEqualTo("SUPPLEMENT");
                    assertThat(r.supplementNumber()).isEqualTo(first.quoteNumber());
                });
    }

    @Test
    @DisplayName("Audit Q3 / Q2 / C2: a merge ask waiting on the base quote holds the contract - not sent, not signed on "
            + "paper or by the customer (CONTRACT_MERGE_ASK_PENDING, naming the quote); the supplement lists the ask with "
            + "its base quote and refuses to be sent naming the base; a supplement opened on a SENT contract tells Sales")
    void aMergeAskOnTheBaseQuoteHoldsTheContract() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        com.stockflow.support.SalesOwners owners = new com.stockflow.support.SalesOwners(context);
        UUID owner = sales.userId();   // the salesperson acting here looks after the customer, and is the one told
        owners.grant(owner, "SALES_STAFF");
        owners.own(customerId, owner);
        SalesContracts.ContractView drawn = drawn(orderId, oneBatch(orderId));
        assertThat(drawn.mergeAskPending()).isFalse();

        UUID ask = pendingMergeAsk(base.id());
        assertThat(asSales(() -> contracts.get(orderId)).mergeAskPending()).isTrue();
        assertThatThrownBy(() -> asSales(() -> contracts.send(sales, orderId, drawn.version()))).satisfies(e -> {
            assertThat(code(e)).isEqualTo(ErrorCode.CONTRACT_MERGE_ASK_PENDING);
            assertThat(((BusinessException) e).details()).containsEntry("count", 1)
                    .containsEntry("quoteNumber", base.quoteNumber());
        });
        assertThat(asSales(() -> contracts.get(orderId)).status()).isEqualTo("DRAFT");

        declined(ask);
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId,
                asSales(() -> contracts.get(orderId)).version()));
        assertThat(sent.status()).isEqualTo("SENT");
        assertThat(sent.mergeAskPending()).isFalse();

        UUID second = pendingMergeAsk(base.id());
        SalesContracts.ContractView waiting = asSales(() -> contracts.get(orderId));
        assertThat(waiting.mergeAskPending()).isTrue();
        assertThat(waiting.canSign()).as("the portal hides the sign button").isFalse();
        assertThat(contracts.customerContract(customerId, orderId).mergeAskPending()).isTrue();
        assertThatThrownBy(() -> contracts.customerSigned(customerId, portal.userId(), orderId, waiting.version(),
                null)).satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.CONTRACT_MERGE_ASK_PENDING);
                    assertThat(((BusinessException) e).details()).containsEntry("quoteNumber", base.quoteNumber());
                });
        assertThatThrownBy(() -> signed(orderId, waiting)).extracting(QuoteSupplementIntegrationTest::code)
                .isEqualTo(ErrorCode.CONTRACT_MERGE_ASK_PENDING);

        // Q2: the asks wait on the base quote; the supplement shows them and its refusal names the base.
        Quotes.QuoteView opened = supplements.open(sales, base.id(), UUID.randomUUID(), null);
        Quotes.QuoteView supplement = quotes.get(sales, opened.id());
        assertThat(supplement.baseQuotePendingMergeAsks()).singleElement().satisfies(a -> {
            assertThat(a.requestId()).isEqualTo(second);
            assertThat(a.baseQuoteId()).isEqualTo(base.id());
            assertThat(a.baseQuoteNumber()).isEqualTo(base.quoteNumber());
            assertThat(a.baseQuoteVersion()).isEqualTo(quotes.get(sales, base.id()).version());
        });
        assertThatThrownBy(() -> quotes.get(portal, opened.id())).as("an unsent supplement is Sales' alone")
                .isInstanceOf(com.stockflow.common.error.NotFoundException.class);
        Quotes.QuoteView changed = quotes.edit(sales, opened.id(), supplement.version(), supplementDraft(supplement,
                List.of(new Quotes.Line(cup, 5, tiers(), false, null, BigDecimal.ZERO, null, lineOf(orderId, cup))),
                List.of(), List.of()));
        assertThatThrownBy(() -> quotes.send(sales, opened.id(), changed.version())).satisfies(e -> {
            assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_MERGE_ASK_PENDING);
            assertThat(((BusinessException) e).details()).containsEntry("baseQuoteNumber", base.quoteNumber())
                    .containsEntry("baseQuoteId", base.id().toString());
        });

        // C2: opened on a SENT contract and not sent yet - Sales hear the customer cannot sign meanwhile.
        assertThat(asSales(() -> contracts.get(orderId)).supplementInPreparation()).isTrue();
        assertThat(contracts.customerContract(customerId, orderId).supplementInPreparation()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? "
                + "AND dedupe_key = ?", Long.class, owner, "supplement-blocks-signing:" + opened.id())).isEqualTo(1);
    }

    /** A customer's merge ask waiting on {@code quoteId}, as the design module stores one (one line: the cup). */
    private UUID pendingMergeAsk(UUID quoteId) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            UUID project = jdbc.queryForObject("SELECT project_id FROM ordering.quote WHERE id = ?", UUID.class,
                    quoteId);
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, status, created_at,
                        merge_quote_id)
                    VALUES (?, ?, ?, 'OPEN', NOW(), ?)""", id, project, portal.userId(), quoteId);
        });
        return id;
    }

    /** Sales declined the ask (as {@code QuoteRequestMergeService.decline} leaves it). */
    private void declined(UUID ask) {
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE design.design_project_quote_request SET merge_outcome = 'DECLINED',
                    merge_decided_at = NOW(), merge_decline_reason = 'Bao gia rieng' WHERE id = ?""", ask));
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    private static ErrorCode code(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).errorCode();
    }

    private static List<Quotes.Tier> tiers() {
        return List.of(new Quotes.Tier(1, new BigDecimal("3000")));
    }

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes, freightBudgets, customers);
    }

    /** A standard quote of {@code cartons} per SKU, each with its plate fee, sent, accepted as offered and converted. */
    private Quotes.QuoteView converted(Map<String, Integer> cartons) {
        List<Quotes.Line> lines = new ArrayList<>();
        List<Quotes.Fee> fees = new ArrayList<>();
        new java.util.TreeMap<>(cartons).forEach((sku, n) -> {
            lines.add(new Quotes.Line(sku, n, tiers()));
            fees.add(new Quotes.Fee(FeeKind.PLATE_FEE, sku, new BigDecimal("500000")));
        });
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, lines, null, fees);
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, draft));
        Quotes.QuoteView sent = sendable().send(sales, drafted.id(), drafted.version());
        Quotes.QuoteView accepted = acceptedAsSent(sent);
        Quotes.QuoteView done = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null,
                null));
        assertThat(status(done.convertedOrder().orderId())).isEqualTo(OrderStatus.DRAFT);
        return done;
    }

    /** A standard quote of 4 cups and 2 mugs, their plate fees and a shipping fee of 40 000 (the cups' surcharge), sent. */
    private Quotes.QuoteView sentWithAShippingFee() {
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(cup, 4, tiers()), new Quotes.Line(mug, 2, tiers())), null,
                List.of(new Quotes.Fee(FeeKind.PLATE_FEE, cup, new BigDecimal("500000")),
                        new Quotes.Fee(FeeKind.PLATE_FEE, mug, new BigDecimal("500000")),
                        new Quotes.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("40000"))));
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, draft));
        Quotes.QuoteView sent = sendable().send(sales, drafted.id(), drafted.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        return sent;
    }

    /**
     * The quote's estimates as the vehicle budget wrote them until 2026-12-05 (V20270204000220 - V20270319000100): a
     * BUDGET row asked on demand and the SENT one copied from it, with the route, the contingency, the budget and each
     * line's budget per carton in its JSON; no DISTANCE row. The table is append-only, so its trigger is set aside for
     * this one rewrite of the test's own rows.
     */
    private void asSentBeforeTheBudgetWent(UUID quoteId) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("CREATE TEMP TABLE legacy_estimate ON COMMIT DROP AS SELECT * FROM "
                    + "ordering.quote_shipping_estimate WHERE quote_id = ?", quoteId);
            jdbc.update("DELETE FROM ordering.quote_shipping_estimate WHERE quote_id = ?", quoteId);
            jdbc.update("""
                    INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint,
                        planned_delivery_batches, cartons, volume_m3, weight_kg, missing, whole_vehicles,
                        per_batch_vehicles, method, origin_warehouse_id, delivery_province_code, route_kind,
                        contingency_percent, status, not_priced_reason, estimated_cost, budget, batches, line_budgets,
                        shipping_fee, surcharges, computed_by, computed_at, created_at, freight_policy_id,
                        freight_policy_version, freight_status, freight_km, freight_band_code, freight_batches,
                        freight_fee, freight_origin_key)
                    SELECT gen_random_uuid(), quote_id, revision, kind, lines_fingerprint, planned_delivery_batches,
                        cartons, volume_m3, weight_kg, missing, NULL, NULL, 'BUDGET', origin_warehouse_id,
                        delivery_province_code, 'INTRA_PROVINCE', 10.00, 'PRICED', NULL, 1000000, 1100000, '[]',
                        (SELECT jsonb_agg(x || '{"budgetShare": 550000, "budgetPerCarton": 91666.6667,
                                                  "budgetSurchargePerCarton": 91667}'::jsonb)
                           FROM jsonb_array_elements(e.line_budgets) x),
                        shipping_fee, surcharges, computed_by, computed_at, created_at, freight_policy_id,
                        freight_policy_version, freight_status, freight_km, freight_band_code, freight_batches,
                        freight_fee, freight_origin_key
                      FROM legacy_estimate e""");
        });
    }

    /** Accepted by the customer as offered, then converted by Sales; the order's id. */
    private UUID convertedAsSent(Quotes.QuoteView sent) {
        Quotes.QuoteView accepted = acceptedAsSent(sent);
        assertThat(accepted.status()).isEqualTo(QuoteStatus.ACCEPTED);
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
    }

    private Map<String, BigDecimal> feeLines(UUID orderId) {
        Map<String, BigDecimal> fees = new java.util.TreeMap<>();
        jdbc.queryForList("SELECT kind::text AS kind, sum(amount) AS amount FROM ordering.order_fee_line "
                + "WHERE order_id = ? GROUP BY kind::text", orderId).forEach(row -> fees.put((String) row.get("kind"),
                (BigDecimal) row.get("amount")));
        return fees;
    }

    private static List<String> planOf(SalesContracts.ContractView contract) {
        return contract.paymentPlan().stream().map(i -> i.amount().stripTrailingZeros().toPlainString()).toList();
    }

    /** Sent as it is (a fresh budget estimate when the offer changed), then accepted by the customer as offered. */
    private Quotes.QuoteView acceptedAsSent(Quotes.QuoteView quote) {
        Quotes.QuoteView sent = quote;
        if (quote.status() == QuoteStatus.DRAFT) {
            Quotes.QuoteView ready = quotes.get(sales, quote.id());
            if (ready.freight() == null || !ready.freight().matchesOffer()) {
                sendable().estimate(sales, ready);
                ready = quotes.get(sales, quote.id());
            }
            sent = quotes.send(sales, quote.id(), ready.version());
        }
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        Map<UUID, Integer> as = new LinkedHashMap<>();
        seen.lines().forEach(line -> as.put(line.id(), line.cartons()));
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(), as));
    }

    /** The supplement's offer as Sales write it: the lines they add or change, the order lines they remove. */
    private Quotes.Draft supplementDraft(Quotes.QuoteView supplement, List<Quotes.Line> lines, List<UUID> removed,
                                         List<Quotes.Fee> fees) {
        return new Quotes.Draft(supplement.validUntil(), supplement.terms(), lines, null, fees, null, null, null,
                null, DemoData.WAREHOUSE_HCM, removed);
    }

    private List<SalesContracts.Batch> oneBatch(UUID orderId) {
        return List.of(new SalesContracts.Batch(today.plusDays(21), today.plusDays(23), jdbc.queryForList(
                "SELECT id, cartons FROM ordering.order_line WHERE order_id = ? ORDER BY sku", orderId).stream()
                .map(row -> new SalesContracts.BatchLine((UUID) row.get("id"), (Integer) row.get("cartons")))
                .toList()));
    }

    private static List<SalesContracts.Installment> onSigning() {
        return List.of(new SalesContracts.Installment("Thanh toan khi ky", "ON_SIGNING", null, new BigDecimal("100"),
                0, null));
    }

    private SalesContracts.ContractView drawn(UUID orderId, List<SalesContracts.Batch> schedule) {
        return asSales(() -> contracts.create(sales, orderId, new SalesContracts.Draft(null, schedule, onSigning())));
    }

    private SalesContracts.ContractView signed(UUID orderId, SalesContracts.ContractView sent) {
        byte[] scan = TestPdfs.blank();
        return asSales(() -> contracts.sign(sales, orderId, sent.version(), IncomingFiles.sent(List.of(
                new FileUpload("signed.pdf", "application/pdf", scan.length, new ByteArrayInputStream(scan)))), today));
    }

    private OrderStatus status(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    private UUID lineOf(UUID orderId, String sku) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?", UUID.class,
                orderId, sku);
    }

    private Map<String, Integer> cartonsOf(UUID orderId) {
        Map<String, Integer> cartons = new LinkedHashMap<>();
        jdbc.queryForList("SELECT sku, cartons FROM ordering.order_line WHERE order_id = ?", orderId)
                .forEach(row -> cartons.put((String) row.get("sku"), (Integer) row.get("cartons")));
        return cartons;
    }
}
