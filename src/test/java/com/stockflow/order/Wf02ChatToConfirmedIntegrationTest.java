package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.service.ChatCardActions;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.design.internal.service.DesignProjectQuoteRequestService;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.support.Await;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.VatOfTheDay;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DS-02a as the presenter walks it, in one go, on the rows db/demo's WF-02 seed ({@code V20261124000600}) leaves: the
 * demo customer's approved design "Ly giấy 12oz logo xanh", its SKU {@code LY-GIAY-DEMO-12OZ-XANH} (cartons of 1,000,
 * never produced), the customer's own price by cartons (from 20 at 1,250, from 50 at 1,150, from 100 at 1,050 a cup) and
 * the conversation about the design that {@code demo.sales} is in charge of - so the seed is proven to be what the demo
 * needs, not only to load. Every step goes through the service the screen calls, on behalf of the seeded account that
 * presses it; the chat's cards are drawn by the real listeners, after commit.
 *
 * <ol>
 *   <li>The customer asks a quote on the design - added to its project's quote request, the only quote request since
 *       the owner's decision of 2026-12-01: the system posts the request's QUOTE_REQUEST card into the customer's
 *       open conversation (16 §4.2 step 5, BR-11).</li>
 *   <li>Sales confirm a pricing request from it (CONFIRM_REQUEST on the card leads there; the card ACTED), the
 *       coordinator confirms it can be delivered on schedule (owner 20/12), the accountant costs it and Sales draw the quote from it (quote rework 18/12,
 *       ADR-0022): a DRAFT of the request's cartons and batches, its plate fee prefilled.</li>
 *   <li>Sales price it - 1,050 a cup, the plate fee - and send: the QUOTE card appears.</li>
 *   <li>The customer accepts on the card - below the MOQ refused, 100 cartons taken at the 100-carton tier.</li>
 *   <li>Sales convert, draw the contract of two batches and three instalments (ON_SIGNING 30% / BEFORE_DELIVERY batch 1
 *       / AFTER_DELIVERY batch 2), send it (its card appears), upload the signed scan (the card ACTED).</li>
 *   <li>The accountant records the instalment on signing: the order is CONFIRMED by itself.</li>
 * </ol>
 *
 * <p>The money, from one line: 100 cartons x 1,000 cups x 1,050 = 105,000,000; plate fee 1,500,000; VAT at the day's
 * STANDARD rate of each ({@link VatOfTheDay}) - at 10%, 10,500,000 + 150,000, total with tax 117,150,000 = 35,145,000
 * on signing + 41,002,500 + 41,002,500; at 8% (through 2026), 115,020,000 = 34,506,000 + 40,257,000 + 40,257,000.</p>
 *
 * <p>The context is {@link Wf02SalesFlowIntegrationTest}'s (same configuration and mocks), so it starts nothing new.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.provider=smtp", "stockflow.notification.email.customer.enabled=false"})
class Wf02ChatToConfirmedIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration ASYNC = Duration.ofSeconds(15);

    private static final UUID CUSTOMER = DemoData.CUSTOMER_ID;
    private static final UUID CUSTOMER_ACCOUNT = DemoData.demoId("demo:wf02:user:demo.khachhang");
    private static final UUID SALES = DemoData.demoId("demo:wf02:user:demo.sales");
    private static final UUID ACCOUNTANT = DemoData.demoId("demo:wf02:user:demo.ketoan");
    private static final UUID DESIGN = DemoData.demoId("demo:wf02:design");
    private static final UUID CONVERSATION = DemoData.demoId("demo:wf02:conversation:ds02a");
    private static final String SKU = "LY-GIAY-DEMO-12OZ-XANH";

    @Autowired DesignProjectQuoteRequestService quoteRequests;
    @Autowired ChatCardActions cardActions;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.PricingRequestService pricing;
    @Autowired com.stockflow.order.internal.service.PricingFeasibilityService feasibility;
    @Autowired com.stockflow.order.internal.service.PricingCostService costing;
    @Autowired com.stockflow.order.internal.service.QuoteFromPricingRequestService drawing;
    @Autowired com.stockflow.order.internal.domain.PricingRequestRepository pricingRows;
    @Autowired com.stockflow.order.internal.repository.SkuCostSheetJpaRepository sheets;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired PaymentReceiptService receipts;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired jakarta.persistence.EntityManager entityManager;
    @Autowired ObjectMapper json;
    @MockitoBean JavaMailSenderImpl mail;

    private final CurrentUser portal = new CurrentUser(CUSTOMER_ACCOUNT, "demo.khachhang", Set.of(Role.CUSTOMER),
            Set.of(), DataScope.ALL, Set.of(), Set.of());
    // Drawing a quote needs sales-quotes:CREATE (WF-02 AUTH-2), as Sales Staff hold it.
    private final CurrentUser sales = new CurrentUser(SALES, "demo.sales", Set.of(Role.SALES_STAFF),
            Set.of(PermissionCode.parse("sales-quotes:CREATE")), DataScope.ALL, Set.of(), Set.of());

    @Test
    @DisplayName("DS-02a in demo order on the seed: request on the approved design -> QUOTE_REQUEST card -> pricing "
            + "request confirmed, confirmed feasible, costed -> quote drawn -> price, plate fee, VAT -> QUOTE card -> accepted >= MOQ -> order + contract of 2 batches -> "
            + "sent, signed -> receipt on signing -> CONFIRMED by itself")
    void ds02aFromTheChatToAConfirmedOrder() throws Exception {
        LocalDate today = LocalDate.now(VIETNAM);
        // The quote is drawn up today, so its VAT is the day's STANDARD rate (8% through 2026, 10% after).
        BigDecimal rate = VatOfTheDay.standard(jdbc);
        BigDecimal tax = VatOfTheDay.tax(105_000_000, rate).add(VatOfTheDay.tax(1_500_000, rate));
        BigDecimal total = new BigDecimal("106500000").add(tax);
        BigDecimal onSigning = total.multiply(new BigDecimal("0.30")).setScale(0, java.math.RoundingMode.HALF_UP);
        BigDecimal perBatch = total.subtract(onSigning).divide(BigDecimal.TWO);

        // 1. The customer adds the design to its project's quote request; the system's card lands in the
        // conversation (BR-11).
        UUID project = jdbc.queryForObject("SELECT project_id FROM design.design_draft WHERE id = ?", UUID.class,
                DESIGN);
        // The seed's DS-02b order (SO-20261120-900001, its contract sent, not signed) already carries this design: asked
        // again, it is a quote of its own (flow audit 2026-12-03 §3.2, SEPARATE), not a change of that order.
        UUID requestId = quoteRequests.addLines(project, CUSTOMER_ACCOUNT,
                List.of(new DesignProjectQuoteRequestService.LineInput(DESIGN, 60,
                        com.stockflow.design.internal.domain.WhenAsked.SEPARATE)), today.plusDays(30), null)
                .request().id();
        UUID requestCard = awaitCard("QUOTE_REQUEST", "requestId", requestId);
        // Q8 (V20270301000800): a card of the project's document lands in the project's own conversation, not in the
        // seed's general one.
        UUID conversation = UUID.fromString(card(requestCard).path("conversation").asText());
        assertThat(conversation).isNotEqualTo(CONVERSATION);
        assertThat(jdbc.queryForObject("SELECT project_id FROM chat.conversation WHERE id = ?", UUID.class,
                conversation)).isEqualTo(project);
        assertThat(card(requestCard).path("sender").asText()).as("BR-11: the system's").isEqualTo("SYSTEM");
        assertThat(card(requestCard).path("state").asText()).isEqualTo("OPEN");
        assertThat(payload(requestCard).path("scope").asText()).isEqualTo("PROJECT");
        assertThat(payload(requestCard).path("lines")).singleElement().satisfies(line -> {
            assertThat(line.path("designStatus").asText()).isEqualTo("APPROVED");
            assertThat(line.path("customerSku").asText()).isEqualTo(SKU);
            assertThat(line.path("cartons").asInt()).isEqualTo(60);
        });

        // 2. Sales confirm a pricing request of the request (CONFIRM_REQUEST on the card is navigation to it): 100
        // cartons in the contract's two batches, to the customer's shipping address. The request card is ACTED and the
        // project's request closed. The coordinator confirms it feasible, the accountant costs the line, Sales draw the quote.
        UUID address = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = 'SHIPPING' "
                + "ORDER BY is_default DESC, id LIMIT 1", UUID.class, CUSTOMER);
        com.stockflow.order.internal.service.PricingRequestViews.Detail confirmed = asStaff(() -> pricing.create(sales,
                new com.stockflow.order.internal.service.PricingRequestService.Create(UUID.randomUUID(),
                        com.stockflow.order.internal.domain.PricingRequestSource.QUOTE_REQUEST, CUSTOMER, requestId,
                        null, null, null, 2, null, List.of(), address, null, List.of(
                        new com.stockflow.order.internal.service.PricingRequestService.LineInput(SKU, DESIGN, 100,
                                List.of(50, 50), null))))).request();
        Await.until("the request card answered by the pricing request", ASYNC,
                () -> "ACTED".equals(card(requestCard).path("state").asText()));
        UUID coordinator = tx.execute(s -> com.stockflow.support.ReferenceRows.user(entityManager));
        // The coordinator reads every customer's request by holding production-pricing-routes (PricingRequestReads).
        CurrentUser routing = new CurrentUser(coordinator, "coordinator", Set.of(Role.PRODUCTION_COORDINATOR),
                Set.of(PermissionCode.of(com.stockflow.order.internal.service.OrderPermissions.PRICING_ROUTES,
                        com.stockflow.common.security.Action.READ), PermissionCode.of(
                        com.stockflow.order.internal.service.OrderPermissions.PRICING_ROUTES,
                        com.stockflow.common.security.Action.UPDATE)),
                DataScope.ALL, Set.of(), Set.of());
        new com.stockflow.support.PricingRequests(pricingRows, sheets, tx, jdbc, entityManager).printingWarehouse();
        UUID requestLine = confirmed.lines().getFirst().id();
        com.stockflow.order.internal.service.PricingRequestViews.Detail routed = WithCurrentUser.call(routing,
                DataScope.ALL, () -> feasibility.confirm(routing, confirmed.id(),
                        new com.stockflow.order.internal.service.PricingFeasibilityService.Confirm(confirmed.version(),
                                null)));
        CurrentUser accounting = new CurrentUser(ACCOUNTANT, "demo.ketoan", Set.of(Role.ACCOUNTANT),
                Set.of(PermissionCode.of(com.stockflow.order.internal.service.OrderPermissions.PRICING_ROUTES,
                        com.stockflow.common.security.Action.READ)),
                DataScope.ALL, Set.of(), Set.of());
        WithCurrentUser.call(accounting, DataScope.ALL, () -> costing.enter(accounting, confirmed.id(),
                new com.stockflow.order.internal.service.PricingCostService.Enter(routed.version(), null, null,
                        List.of(new com.stockflow.order.internal.service.PricingCostService.LineCost(requestLine,
                                new BigDecimal("700"))))));
        UUID quoteId = asStaff(() -> drawing.draw(sales, confirmed.id(), null)).quote().id();
        Quotes.QuoteView drafted = quotes.get(sales, quoteId);
        assertThat(drafted.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(drafted.pricingRequest().id()).isEqualTo(confirmed.id());
        assertThat(drafted.lines()).singleElement().satisfies(line -> {
            assertThat(line.sku()).isEqualTo(SKU);
            assertThat(line.cartons()).as("the request's cartons").isEqualTo(100);
            assertThat(line.unitsPerCarton()).isEqualTo(1000);
            assertThat(line.batchCartons()).containsExactly(50, 50);
            assertThat(line.proposedUnitPrice()).as("the suggested price from the request's cost").isPositive();
        });
        assertThat(drafted.fees()).singleElement().satisfies(fee -> {
            assertThat(fee.kind()).isEqualTo(FeeKind.PLATE_FEE);
            assertThat(fee.sku()).isEqualTo(SKU);
        });

        // 3. Sales price the carton (1,050 a cup, above the suggested price) and the plate fee, and send: the quote's
        // card appears where the request was.
        Quotes.QuoteView priced = quotes.edit(sales, quoteId, drafted.version(), new Quotes.PricedEdit(
                drafted.validUntil(), null, List.of(new Quotes.PricedLine(drafted.lines().getFirst().id(),
                new BigDecimal("1050000"), null, null)),
                List.of(new Quotes.Fee(FeeKind.PLATE_FEE, SKU, new BigDecimal("1500000"))), List.of()));
        assertThat(priced.proposedTotal()).as("105,000,000 + 1,500,000 + VAT")
                .isEqualByComparingTo(new BigDecimal("106500000").add(VatOfTheDay.tax(105_000_000, rate))
                        .add(VatOfTheDay.tax(1_500_000, rate)));
        Quotes.QuoteView sent = quotes.send(sales, quoteId, priced.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        UUID quoteCard = awaitCard("QUOTE", "quoteId", quoteId);
        assertThat(card(quoteCard).path("conversation").asText()).isEqualTo(conversation.toString());
        assertThat(card(quoteCard).path("state").asText()).isEqualTo("OPEN");
        assertThat(payload(quoteCard).path("status").asText()).isEqualTo("SENT");
        UUID line = UUID.fromString(payload(quoteCard).path("lines").get(0).path("id").asText());
        long version = payload(quoteCard).path("version").asLong();

        // 4. The customer accepts on the card: other cartons than offered refused (VC-16), the card still open; the
        // 100 cartons offered taken.
        assertThatThrownBy(() -> cardActions.customerAct(portal, conversation, quoteCard, action("ACCEPT", version,
                Map.of(line, 10)))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.QUOTE_ACCEPTANCE_CARTONS_FIXED));
        assertThat(card(quoteCard).path("state").asText()).isEqualTo("OPEN");
        cardActions.customerAct(portal, conversation, quoteCard, action("ACCEPT", version, Map.of(line, 100)));
        assertThat(card(quoteCard).path("state").asText()).isEqualTo("ACTED");
        assertThat(payload(quoteCard).path("status").asText()).isEqualTo("ACCEPTED");
        Quotes.QuoteView accepted = quotes.get(sales, quoteId);
        assertThat(accepted.lines().getFirst().acceptedUnitPrice()).as("the 100-carton tier")
                .isEqualByComparingTo("1050");
        assertThat(accepted.acceptedTotal()).as("105,000,000 + 1,500,000 + VAT (10,650,000 at 10%)")
                .isEqualByComparingTo(total);

        // 5. Sales convert it: the DRAFT order is the accepted quote, line, fee and VAT, to the dong.
        UUID orderId = quotes.convert(sales, quoteId, new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
        assertThat(status(orderId)).isEqualTo(OrderStatus.DRAFT);
        assertThat(orders.findById(orderId).orElseThrow().total().amount()).isEqualByComparingTo(total);
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT sum(round(l.quantity * l.unit_price) + l.tax_amount) FROM ordering.order_line l
                         WHERE l.order_id = o.id)
                     + (SELECT coalesce(sum(f.amount + f.tax_amount), 0) FROM ordering.order_fee_line f
                         WHERE f.order_id = o.id)
                  FROM ordering.customer_order o WHERE o.id = ?""", BigDecimal.class, orderId))
                .as("total with tax = the lines + the fees + each one's VAT").isEqualByComparingTo(total);
        assertThat(jdbc.queryForObject("SELECT tax_amount FROM ordering.customer_order WHERE id = ?", BigDecimal.class,
                orderId)).isEqualByComparingTo(tax);

        // ... the contract: 50 + 50 cartons, 30% on signing, batch 1 before its delivery, batch 2 after it.
        UUID orderLine = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class,
                orderId);
        SalesContracts.ContractView drafted2 = asStaff(() -> contracts.create(sales, orderId, new SalesContracts.Draft(
                null, List.of(new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                                List.of(new SalesContracts.BatchLine(orderLine, 50))),
                        new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                                List.of(new SalesContracts.BatchLine(orderLine, 50)))),
                List.of(new SalesContracts.Installment("Dat coc khi ky", "ON_SIGNING", null, new BigDecimal("30"), 3,
                                null),
                        new SalesContracts.Installment("Truoc giao dot 1", "BEFORE_DELIVERY", perBatch, null, null, 1),
                        new SalesContracts.Installment("Sau giao dot 2", "AFTER_DELIVERY", perBatch, null, 30, 2)))));
        assertThat(drafted2.paymentPlan()).extracting(SalesContracts.InstallmentView::amount)
                .usingElementComparator(BigDecimal::compareTo).containsExactly(onSigning, perBatch, perBatch);
        assertThat(drafted2.paymentPlan().stream().map(SalesContracts.InstallmentView::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).as("the plan adds up to the total with tax")
                .isEqualByComparingTo(total);

        SalesContracts.ContractView sentContract = asStaff(() -> contracts.send(sales, orderId, drafted2.version()));
        assertThat(status(orderId)).isEqualTo(OrderStatus.PENDING_CONTRACT);
        UUID contractCard = awaitCard("CONTRACT", "contractId", sentContract.id());
        assertThat(card(contractCard).path("state").asText()).isEqualTo("OPEN");
        assertThat(payload(contractCard).path("paymentPlan")).hasSize(3);

        byte[] scan = TestPdfs.blank();
        SalesContracts.ContractView signed = asStaff(() -> contracts.sign(sales, orderId, sentContract.version(),
                IncomingFiles.sent(List.of(new FileUpload("signed.pdf", "application/pdf", scan.length,
                        new ByteArrayInputStream(scan)))), today));
        assertThat(signed.status()).isEqualTo("SIGNED");
        assertThat(status(orderId)).as("it waits for the instalment on signing").isEqualTo(OrderStatus.PENDING_PAYMENT);
        Await.until("the contract card follows the signature", ASYNC,
                () -> "ACTED".equals(card(contractCard).path("state").asText()));

        // 6. The accountant records the money on signing: the order confirms itself.
        UUID onSigningInstallment = jdbc.queryForObject(
                "SELECT id FROM payment.installment WHERE order_id = ? AND seq = 1", UUID.class, orderId);
        PaymentReceipt receipt = receipts.record(new PaymentReceiptService.RecordReceiptCommand(CUSTOMER,
                "FT" + UUID.randomUUID().toString().replace("-", "").substring(0, 14).toUpperCase(), today, null,
                List.of(new PaymentReceipt.Payment(onSigningInstallment, onSigning)), ACCOUNTANT)).receipt();
        assertThat(receipt.amount()).isEqualByComparingTo(onSigning);
        Await.until("the order confirmed by its receipt", ASYNC, () -> status(orderId) == OrderStatus.CONFIRMED);
        assertThat(jdbc.queryForList("SELECT to_status FROM ordering.order_status_history WHERE order_id = ? "
                + "ORDER BY occurred_at, created_at", String.class, orderId))
                .containsSubsequence("DRAFT", "PENDING_CONTRACT", "PENDING_PAYMENT", "CONFIRMED");

        // The cards as the conversation shows them now.
        assertThat(card(requestCard).path("state").asText()).isEqualTo("ACTED");
        assertThat(card(quoteCard).path("state").asText()).isEqualTo("ACTED");
        assertThat(card(contractCard).path("state").asText()).isEqualTo("ACTED");
        assertThat(jdbc.queryForList("SELECT note FROM chat.conversation_event WHERE conversation_id = ? AND type = "
                + "'CARD_ACTION' ORDER BY occurred_at", String.class, conversation))
                .as("BR-01: who pressed what - the quote drawn in the back office answers the request card with "
                        + "its number (HOP-DONG-API 6.9), logged under the card's old button name; then the acceptance")
                .containsExactly("CREATE_QUOTE", "ACCEPT");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private <T> T asStaff(java.util.function.Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    private static ChatCardActions.Action action(String action, Long version, Map<UUID, Integer> cartons) {
        return new ChatCardActions.Action(action, version, cartons, null, null, null);
    }

    private OrderStatus status(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    /** The card of {@code kind} whose payload names {@code value} as {@code field}, once a listener has posted it. */
    private UUID awaitCard(String kind, String field, UUID value) {
        String sql = "SELECT id FROM chat.message WHERE card_kind = ? AND card_payload ->> ? = ?";
        Await.until(kind + " card of " + value, ASYNC,
                () -> !jdbc.queryForList(sql, UUID.class, kind, field, value.toString()).isEmpty());
        List<UUID> found = jdbc.queryForList(sql, UUID.class, kind, field, value.toString());
        assertThat(found).as("one %s card", kind).hasSize(1);
        return found.getFirst();
    }

    /** A card's conversation, sender, state and payload as stored. */
    private JsonNode card(UUID messageId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT conversation_id, sender_type, card_state, card_payload::text"
                + " AS payload FROM chat.message WHERE id = ?", messageId);
        try {
            return json.createObjectNode().put("conversation", String.valueOf(row.get("conversation_id")))
                    .put("sender", (String) row.get("sender_type")).put("state", (String) row.get("card_state"))
                    .set("payload", json.readTree((String) row.get("payload")));
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalStateException(malformed);
        }
    }

    private JsonNode payload(UUID messageId) {
        return card(messageId).path("payload");
    }

}
