package com.stockflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A customer's ask to merge designs into a live quote of the same project (flow audit 2026-12-03 §4), over HTTP with
 * the real security chain: the customer asks at the version they read, Sales absorb it (the quote takes the lines, the
 * request closes as merged, a second click returns the same quote) or decline it with a reason (the ask becomes the
 * request of its address), the customer withdraws one still waiting, and a quote cancelled under a waiting ask declines
 * it after commit ({@code MergeAskFollowsQuote}). Rows as the design module leaves them ({@link CustomerSkuRows}).
 */
@SecuredIntegrationTest
class QuoteMergeIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;

    private SecuredMvc http;
    private UUID salesId;
    private CurrentUser sales;
    private UUID account;
    private UUID customer;
    private UUID project;
    /** The customer's SHIPPING address: the quotes deliver there (their requests name it) and the asks name it. */
    private UUID address;
    private UUID cup;
    private String cupSku;
    private UUID mug;
    private String mugSku;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        salesId = people.staff("SALES_STAFF");
        sales = new CurrentUser(salesId, "sales-" + salesId, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        account = people.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        new SalesOwners(context).own(customer, salesId);
        address = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, province,
                                              country, is_default, ward_code, province_code, version, created_at,
                                              created_by)
                VALUES (?, ?, 'SHIPPING', 'Nguyen Van Nhan', '0901234567', '12 Nguyen Hue', 'Phuong Ben Nghe',
                        'Thanh pho Ho Chi Minh', 'VN', TRUE, '26734', '79', 0, NOW(), 'test')""", address, customer));
        project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account));
        CustomerSkuRows.Issued first = approved();
        cup = CustomerSkuRows.designOf(jdbc, first);
        cupSku = first.sku();
        CustomerSkuRows.Issued second = approved();
        mug = CustomerSkuRows.designOf(jdbc, second);
        mugSku = second.sku();
    }

    @Test
    @DisplayName("§4.3-§4.4: Sales absorb a waiting ask - a new design is a new line, one on the quote takes the "
            + "cartons asked; the request closes as merged; absorbing again returns the quote unchanged")
    void salesAbsorbAWaitingAsk() throws Exception {
        Quotes.QuoteView quote = draft();
        JsonNode ask = data(askMerge(quote, quote.version(), mug, 4, null, cup, 12, "REPLACE")
                .andExpect(status().isCreated()));
        UUID request = UUID.fromString(ask.path("id").asText());
        assertThat(column(request, "merge_quote_id")).isEqualTo(quote.id().toString());
        assertThat(quotes.get(sales, quote.id()).pendingMergeAsks()).singleElement()
                .satisfies(waiting -> assertThat(waiting.requestId()).isEqualTo(request));

        long version = quotes.get(sales, quote.id()).version();
        absorb(quote.id(), request, version).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(quote.id().toString()));

        // 6.6 (ADR-0022): the ask goes into a revision of the quote's pricing request, routed and costed again; the
        // quote keeps its lines until Sales rebase it on that revision.
        Quotes.QuoteView merged = quotes.get(sales, quote.id());
        assertThat(cartons(merged)).containsExactlyInAnyOrderEntriesOf(Map.of(cupSku, 10));
        assertThat(merged.pricingRequest().pendingRevision()).as("the revision it waits for").isNotNull();
        assertThat(merged.pendingMergeAsks()).isEmpty();
        assertThat(column(request, "status")).isEqualTo("CLOSED");
        assertThat(column(request, "merge_outcome")).isEqualTo("ABSORBED");
        assertThat(column(request, "merged_into_quote_id")).isEqualTo(quote.id().toString());
        assertThat(decisions(request, "ABSORBED")).as("the project's history names it once").isEqualTo(1);

        // A second click, or another salesperson's: the quote it went into, nothing changed again.
        absorb(quote.id(), request, version).andExpect(status().isOk());
        assertThat(quotes.get(sales, quote.id()).version()).isEqualTo(merged.version());
        assertThat(decisions(request, "ABSORBED")).isEqualTo(1);

        // Rebased on the costed revision: a new design is a new line, the one on the quote takes the cartons asked.
        assertThat(cartons(drawnQuotes.rebased(sales, quote.id(), Map.of())))
                .containsExactlyInAnyOrderEntriesOf(Map.of(cupSku, 12, mugSku, 4));
    }

    @Test
    @DisplayName("SOAT-CODE-8 #4: a SKU reusing the plates the quote already charges is merged in - the absorption "
            + "succeeds and the quote keeps one plate fee, on the line that carried it")
    void aMergedSkuSharingTheChargedPlatesKeepsOneFee() throws Exception {
        // The rule charges the smallest SKU code of a shared set: the quote carries the larger one's fee, so the merge
        // brings in the SKU the rule would prefer - the case that answered 400 before.
        boolean cupFirst = cupSku.compareTo(mugSku) > 0;
        String charged = cupFirst ? cupSku : mugSku;
        String merged = cupFirst ? mugSku : cupSku;
        UUID mergedDesign = cupFirst ? mug : cup;
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, charged));
        UUID mergedSkuId = jdbc.queryForObject("SELECT id FROM product.customer_skus WHERE sku = ?", UUID.class,
                merged);
        Quotes.QuoteView quote = drawnQuotes.create(sales, customer, new Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(charged, 10, List.of(new Quotes.Tier(1, new BigDecimal("3000")))))));
        assertThat(quote.fees()).singleElement().satisfies(fee -> assertThat(fee.sku()).isEqualTo(charged));
        tx.executeWithoutResult(s -> PlateSetRows.shareInstead(jdbc, set, mergedSkuId));

        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mergedDesign, 4, null)
                .andExpect(status().isCreated())).path("id").asText());
        absorb(quote.id(), request, quotes.get(sales, quote.id()).version()).andExpect(status().isOk());

        Quotes.QuoteView after = drawnQuotes.rebased(sales, quote.id(), Map.of());
        assertThat(cartons(after)).containsExactlyInAnyOrderEntriesOf(Map.of(charged, 10, merged, 4));
        assertThat(after.fees()).filteredOn(fee -> fee.kind() == com.stockflow.order.api.FeeKind.PLATE_FEE)
                .as("one making, one fee").singleElement()
                .satisfies(fee -> assertThat(fee.sku()).isEqualTo(charged));
        assertThat(after.priceCheck().plateFees()).filteredOn(check -> check.sku().equals(merged)).singleElement()
                .satisfies(check -> assertThat(check.reason()).isEqualTo("SHARED_ON_QUOTE"));
    }

    @Test
    @DisplayName("§4.3: an ask naming a version of the quote that is not its version now is refused")
    void anAskAtAnOldVersionIsRefused() throws Exception {
        Quotes.QuoteView quote = draft();
        askMerge(quote, quote.version() + 1, mug, 4, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_MERGE_TARGET_CHANGED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_project_quote_request WHERE "
                + "merge_quote_id = ?", Long.class, quote.id())).isZero();
    }

    @Test
    @DisplayName("§4.4: a decline says why and makes the ask the request of its address; deciding it again is refused")
    void salesDeclineAWaitingAsk() throws Exception {
        Quotes.QuoteView quote = draft();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        decline(quote.id(), request, "Mau ly nay can bao gia rieng").andExpect(status().isOk());

        assertThat(column(request, "merge_outcome")).isEqualTo("DECLINED");
        assertThat(column(request, "merge_decline_reason")).isEqualTo("Mau ly nay can bao gia rieng");
        assertThat(column(request, "status")).as("no other request open at its address: it becomes that one")
                .isEqualTo("OPEN");
        assertThat(cartons(quotes.get(sales, quote.id()))).containsOnlyKeys(cupSku);

        decline(quote.id(), request, "again").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_MERGE_ASK_NOT_PENDING"));
        absorb(quote.id(), request, quotes.get(sales, quote.id()).version()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_MERGE_ASK_NOT_PENDING"));
    }

    @Test
    @DisplayName("§4.5: the customer withdraws a waiting ask and closes it; once withdrawn Sales cannot absorb it")
    void theCustomerWithdrawsAWaitingAsk() throws Exception {
        Quotes.QuoteView quote = draft();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        http.asCustomer(account, post("/api/v1/design-project-quote-requests/" + request + "/merge-withdrawal")
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"CLOSE\"}")).andExpect(status().isOk());

        assertThat(column(request, "merge_outcome")).isEqualTo("WITHDRAWN");
        assertThat(column(request, "status")).isEqualTo("CLOSED");
        absorb(quote.id(), request, quotes.get(sales, quote.id()).version()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_MERGE_ASK_NOT_PENDING"));
    }

    @Test
    @DisplayName("§4.6: a quote cancelled under a waiting ask declines it after commit")
    void aCancelledQuoteDeclinesTheAskWaitingOnIt() throws Exception {
        Quotes.QuoteView quote = draft();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        quotes.cancel(sales, quote.id(), quotes.get(sales, quote.id()).version(), "Khach doi y");

        Await.until("the merge ask declined", Duration.ofSeconds(20),
                () -> "DECLINED".equals(column(request, "merge_outcome")));
        assertThat(column(request, "merge_decline_reason")).isNotBlank();
        assertThat(column(request, "merge_decided_by")).as("who cancelled the quote").isEqualTo(salesId.toString());
    }

    @Test
    @DisplayName("§4.4 step 3, §6.3: an ask merged into a converted quote whose contract nobody signed goes into its "
            + "order's supplementary quote - opened for it - and the order waits for the customer to accept that")
    void anAskOnAConvertedQuoteGoesIntoItsSupplement() throws Exception {
        Quotes.QuoteView quote = converted();
        UUID orderId = quote.convertedOrder().orderId();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        // D16 (ADR-0022): the ask becomes a SUPPLEMENT pricing request of the order, routed and costed like any; the
        // supplementary quote is opened from it once costed.
        absorb(quote.id(), request, quotes.get(sales, quote.id()).version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(quote.id().toString()));
        assertThat(column(request, "merge_outcome")).isEqualTo("ABSORBED");
        assertThat(column(request, "merged_into_quote_id")).isEqualTo(quote.id().toString());
        UUID supplementRequest = jdbc.queryForObject("SELECT id FROM ordering.pricing_request "
                + "WHERE amends_order_id = ? AND source = 'SUPPLEMENT'", UUID.class, orderId);
        UUID warehouse = jdbc.queryForObject("""
                SELECT r.warehouse_id FROM ordering.customer_order o
                  JOIN ordering.pricing_request p ON p.id = o.pricing_request_id
                  JOIN ordering.pricing_request_route r ON r.id = p.current_route_id
                 WHERE o.id = ?""", UUID.class, orderId);
        drawnQuotes.cost(supplementRequest, warehouse, Map.of());
        Quotes.QuoteView drawn = context.getBean(com.stockflow.order.internal.service.QuoteSupplementService.class)
                .open(sales, quote.id(), UUID.randomUUID(), null, supplementRequest);
        assertThat(drawn.quoteNumber()).isEqualTo(quote.quoteNumber() + "-BS1");
        assertThat(drawn.supplement().lines()).extracting(Quotes.SupplementLine::sku, Quotes.SupplementLine::role)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(cupSku, "KEEP"),
                        org.assertj.core.groups.Tuple.tuple(mugSku, "ADD"));
        assertThat(quotes.get(sales, quote.id()).status()).isEqualTo(QuoteStatus.CONVERTED);
        assertThat(jdbc.queryForList("SELECT sku FROM ordering.order_line WHERE order_id = ?", String.class, orderId))
                .as("the order changes only once the customer accepts the supplement").containsExactly(cupSku);
    }

    @Test
    @DisplayName("Requests 1-2: the options say of each deal whether it takes a merge ask and which ask waits on it; "
            + "a design already on the quote is refused with the one conflict shape of QUOTE_REQUEST_DESIGN_ALREADY_ASKED")
    void theOptionsAndTheConflictOfAMergeAsk() throws Exception {
        Quotes.QuoteView quote = draft();
        JsonNode deal = options().path("deals").get(0);
        assertThat(deal.path("quoteId").asText()).isEqualTo(quote.id().toString());
        assertThat(deal.path("mergeable").asBoolean()).isTrue();
        assertThat(deal.path("notMergeableReason").isMissingNode() || deal.path("notMergeableReason").isNull())
                .isTrue();
        assertThat(deal.path("pendingMergeAsk").isMissingNode() || deal.path("pendingMergeAsk").isNull()).isTrue();

        String request = data(askMerge(quote, quote.version(), mug, 4, null).andExpect(status().isCreated()))
                .path("id").asText();
        assertThat(options().path("deals").get(0).path("pendingMergeAsk").asText()).isEqualTo(request);

        // The cup is on the quote at 10 cartons: asked at 12 with no choice, the same shape as an add's conflict.
        askMerge(quote, quotes.get(sales, quote.id()).version(), cup, 12, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"))
                .andExpect(jsonPath("$.details.conflicts[0].index").value(0))
                .andExpect(jsonPath("$.details.conflicts[0].designId").value(cup.toString()))
                .andExpect(jsonPath("$.details.conflicts[0].where").value("QUOTE"))
                .andExpect(jsonPath("$.details.conflicts[0].quoteId").value(quote.id().toString()))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsNow").value(10))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsAsked").value(12))
                .andExpect(jsonPath("$.details.conflicts[0].choices").isArray())
                .andExpect(jsonPath("$.details.conflicts[0].cartons").doesNotExist());
        // The mug waits on the ask at 4: asked again at 6, the conflict names the ask (REQUEST).
        askMerge(quote, quotes.get(sales, quote.id()).version(), mug, 6, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.conflicts[0].where").value("REQUEST"))
                .andExpect(jsonPath("$.details.conflicts[0].requestId").value(request))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsNow").value(4))
                .andExpect(jsonPath("$.details.conflicts[0].cartonsAsked").value(6));
    }

    @Test
    @DisplayName("Request 8: an unsigned order's deal is a SUPPLEMENT - its quoteId the open supplement's (none while "
            + "none is open), baseQuoteId the converted quote's; a merge ask naming either lands on the base")
    void anUnsignedOrdersDealNamesItsSupplement() throws Exception {
        Quotes.QuoteView quote = converted();
        JsonNode before = options().path("deals").get(0);
        assertThat(before.path("kind").asText()).isEqualTo("SUPPLEMENT");
        assertThat(before.path("quoteId").isMissingNode() || before.path("quoteId").isNull()).isTrue();
        assertThat(before.path("baseQuoteId").asText()).isEqualTo(quote.id().toString());

        UUID cupLine = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class,
                quote.convertedOrder().orderId());
        Quotes.QuoteView supplement = drawnQuotes.openSupplement(sales, quote.id(), UUID.randomUUID(), null,
                List.of(new com.stockflow.support.PricingRequests.Line(cupSku, 12, null, cupLine)));
        JsonNode open = options().path("deals").get(0);
        assertThat(open.path("quoteId").asText()).isEqualTo(supplement.id().toString());
        assertThat(open.path("baseQuoteId").asText()).isEqualTo(quote.id().toString());
        assertThat(open.has("supplementNumber")).as("never sent: no number for the customer").isFalse();

        String request = data(askMergeInto(supplement.id(), open.path("quoteVersion").asLong(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText();
        assertThat(column(UUID.fromString(request), "merge_quote_id")).isEqualTo(quote.id().toString());
        assertThat(options().path("deals").get(0).path("pendingMergeAsk").asText()).isEqualTo(request);
    }

    @Test
    @DisplayName("Audit round 2 Q7: a draft with a merge ask waiting is not sent - QUOTE_MERGE_ASK_PENDING - until Sales "
            + "decline (or absorb) the ask")
    void aQuoteWithAWaitingAskIsNotSent() throws Exception {
        Quotes.QuoteView quote = draft();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        Quotes.QuoteView now = quotes.get(sales, quote.id());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> quotes.send(sales, quote.id(), now.version()))
                .isInstanceOf(com.stockflow.common.error.BusinessException.class)
                .extracting(e -> ((com.stockflow.common.error.BusinessException) e).errorCode())
                .isEqualTo(com.stockflow.common.error.ErrorCode.QUOTE_MERGE_ASK_PENDING);
        assertThat(quotes.get(sales, quote.id()).status()).isEqualTo(QuoteStatus.DRAFT);

        decline(quote.id(), request, "Bao gia rieng").andExpect(status().isOk());
        assertThat(new com.stockflow.support.SendableQuotes(quotes)
                .send(sales, quote.id(), quotes.get(sales, quote.id()).version()).status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("Owner decision 2026-12-04 (Q7): a merge ask arriving while the prices wait for the Sales Manager - "
            + "pendingMergeAskCount says so on the quote and in the review queue, and Approve is refused with "
            + "QUOTE_MERGE_ASK_PENDING until Sales decline (or absorb) the ask")
    void pricesAreNotApprovedWhileAMergeAskWaits() throws Exception {
        Quotes.QuoteView waiting = underPriceReview();
        UUID request = UUID.fromString(data(askMerge(waiting, quotes.get(sales, waiting.id()).version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        UUID managerId = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        CurrentUser manager = new CurrentUser(managerId, "manager-" + managerId, Set.of(Role.SALES_MANAGER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        Quotes.QuoteView seen = quotes.get(manager, waiting.id());
        assertThat(seen.pendingMergeAskCount()).isEqualTo(1);
        assertThat(quotes.list(manager, new Quotes.Criteria(customer, null, null, 0, 20, null, true)).items())
                .singleElement().satisfies(row -> assertThat(row.pendingMergeAskCount()).isEqualTo(1));
        http.asRole(Role.SALES_MANAGER, managerId, get("/api/v1/quotes/" + waiting.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pendingMergeAskCount").value(1));

        approve(managerId, waiting.id(), seen.version()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_MERGE_ASK_PENDING"))
                .andExpect(jsonPath("$.details.pendingMergeAsks").value(1));
        Quotes.QuoteView still = quotes.get(sales, waiting.id());
        assertThat(still.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(still.priceReviewPending()).as("the review still waits for the Sales Manager").isTrue();

        decline(waiting.id(), request, "Bao gia rieng").andExpect(status().isOk());
        assertThat(quotes.get(manager, waiting.id()).pendingMergeAskCount()).isZero();
        approve(managerId, waiting.id(), quotes.get(manager, waiting.id()).version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"));
    }

    @Test
    @DisplayName("Owner decision 2026-12-04 (Q7): with a merge ask waiting the Sales Manager may still reject the prices, "
            + "and Sales may still withdraw the review - then the send is refused until the ask is decided")
    void rejectionAndWithdrawalStayOpenWhileAMergeAskWaits() throws Exception {
        UUID managerId = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        CurrentUser manager = new CurrentUser(managerId, "manager-" + managerId, Set.of(Role.SALES_MANAGER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());

        Quotes.QuoteView rejected = underPriceReview();
        askMerge(rejected, quotes.get(sales, rejected.id()).version(), mug, 4, null).andExpect(status().isCreated());
        Quotes.QuoteView afterRejection = quotes.rejectPrice(manager, rejected.id(),
                quotes.get(sales, rejected.id()).version(), "Gia qua thap");
        assertThat(afterRejection.priceReviewPending()).isFalse();
        assertThat(afterRejection.pendingMergeAskCount()).as("the ask still waits for Sales").isEqualTo(1);
    }

    @Test
    @DisplayName("Owner decision 2026-12-04 (Q7): Sales withdraw the review with a merge ask waiting; sending again is "
            + "refused with QUOTE_MERGE_ASK_PENDING until the ask is decided")
    void salesWithdrawTheReviewWhileAMergeAskWaits() throws Exception {
        Quotes.QuoteView waiting = underPriceReview();
        askMerge(waiting, quotes.get(sales, waiting.id()).version(), mug, 4, null).andExpect(status().isCreated());

        Quotes.QuoteView withdrawn = quotes.withdrawPriceReview(sales, waiting.id(),
                quotes.get(sales, waiting.id()).version());
        assertThat(withdrawn.priceReviewPending()).isFalse();
        assertThat(withdrawn.pendingMergeAskCount()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> quotes.send(sales, waiting.id(), withdrawn.version()))
                .isInstanceOf(com.stockflow.common.error.BusinessException.class)
                .extracting(e -> ((com.stockflow.common.error.BusinessException) e).errorCode())
                .isEqualTo(com.stockflow.common.error.ErrorCode.QUOTE_MERGE_ASK_PENDING);
    }

    /** A draft of the cup priced under its floor, sent: it waits for the Sales Manager (BR-Q11). */
    private Quotes.QuoteView underPriceReview() {
        // Cost 2,900 a piece: the floor is 3,190, so 3,000 is under it.
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(cupSku, 10, List.of(new Quotes.Tier(1, new BigDecimal("3000"))))));
        Quotes.QuoteView drafted = drawnQuotes.create(sales, customer, draft, Map.of(cupSku, 2_900L));
        Quotes.QuoteView waiting = new com.stockflow.support.SendableQuotes(quotes)
                .send(sales, drafted.id(), drafted.version());
        assertThat(waiting.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(waiting.priceReviewPending()).isTrue();
        assertThat(waiting.pendingMergeAskCount()).isZero();
        return waiting;
    }

    private ResultActions approve(UUID managerId, UUID quote, long version) throws Exception {
        return http.asRole(Role.SALES_MANAGER, managerId, post("/api/v1/quotes/" + quote + "/price-approval")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + version + "}"));
    }

    @Test
    @DisplayName("Audit round 2 Q4: a request whose merge ask waits is not closed by Sales - QUOTE_REQUEST_MERGE_PENDING; "
            + "a salesperson who may not act for the customer is answered 404 first (owner decision 2026-12-14)")
    void aWaitingMergeAskIsNotClosedByStaff() throws Exception {
        Quotes.QuoteView quote = draft();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        UUID stranger = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        http.asRole(Role.SALES_STAFF, stranger, post("/api/v1/design-project-quote-requests/" + request + "/closure")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Khach da huy\"}"))
                .andExpect(status().isNotFound());
        http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/design-project-quote-requests/" + request + "/closure")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Khach da huy\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_MERGE_PENDING"));
        assertThat(column(request, "status")).isEqualTo("OPEN");
        assertThat(column(request, "merge_outcome")).isNull();
    }

    @Test
    @DisplayName("Audit round 2 Q8: the order of a converted quote is cancelled while a merge ask waits on that quote - "
            + "the system declines the ask after commit, naming the order")
    void aCancelledOrderDeclinesTheAskWaitingOnItsQuote() throws Exception {
        Quotes.QuoteView quote = converted();
        UUID orderId = quote.convertedOrder().orderId();
        UUID request = UUID.fromString(data(askMerge(quote, quote.version(), mug, 4, null)
                .andExpect(status().isCreated())).path("id").asText());

        com.stockflow.support.WithCurrentUser.run(sales, DataScope.ALL, () -> context.getBean(
                com.stockflow.order.api.OrderService.class).cancel(orderId, new com.stockflow.order.api.CancelOrderCommand(
                com.stockflow.order.api.CancellationReasonCode.CUSTOMER_REQUEST, "Khach khong can nua", null, salesId)));

        Await.until("the merge ask declined", Duration.ofSeconds(20),
                () -> "DECLINED".equals(column(request, "merge_outcome")));
        assertThat(column(request, "merge_decline_reason")).contains(quote.convertedOrder().orderNumber());
    }

    @Test
    @DisplayName("Audit round 2 Q12b: a design on a live quote asked again at the very cartons quoted is no conflict - "
            + "left out, the rest asked; asked alone, nothing would be asked: ALREADY_QUOTED_AS_ASKED")
    void aDesignQuotedAsAskedIsNoConflict() throws Exception {
        draft();   // the cup at 10 cartons
        askOrdinary(cup, 10, mug, 4).andExpect(status().isCreated());
        UUID request = jdbc.queryForObject("SELECT id FROM design.design_project_quote_request WHERE project_id = ? "
                + "AND status = 'OPEN'", UUID.class, project);
        assertThat(jdbc.queryForList("SELECT draft_id FROM design.design_project_quote_request_line WHERE request_id = ?",
                UUID.class, request)).as("the cup is quoted as asked: only the mug").containsExactly(mug);

        http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/design-project-quote-requests/" + request + "/closure")
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Da bao gia rieng\"}"))
                .andExpect(status().isOk());
        askOrdinary(cup, 10).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUOTE_REQUEST_DESIGN_ALREADY_ASKED"))
                .andExpect(jsonPath("$.details.conflicts[0].reason").value("ALREADY_QUOTED_AS_ASKED"));
        askOrdinary(cup, 12).andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.conflicts[0].cartonsNow").value(10));
    }

    private ResultActions askOrdinary(Object... designCartons) throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i + 1 < designCartons.length; i += 2) {
            if (!lines.isEmpty()) {
                lines.append(',');
            }
            lines.append("{\"designId\":\"").append(designCartons[i]).append("\",\"cartons\":")
                    .append(designCartons[i + 1]).append('}');
        }
        return http.asCustomer(account, post("/api/v1/design-projects/" + project + "/quote-request-lines")
                .contentType(MediaType.APPLICATION_JSON).content("{\"lines\":[" + lines + "]}"));
    }

    private JsonNode options() throws Exception {
        return data(http.asCustomer(account, get("/api/v1/design-projects/" + project + "/quote-options"))
                .andExpect(status().isOk()));
    }

    // ---- helpers

    /** A quote of the cup, sent as the shipping plan wants it, accepted by the customer as offered and converted. */
    private Quotes.QuoteView converted() {
        Quotes.QuoteView drafted = draft();
        Quotes.QuoteView sent = new com.stockflow.support.SendableQuotes(quotes)
                .send(sales, drafted.id(), drafted.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        CurrentUser portal = new CurrentUser(account, "portal-" + account, Set.of(Role.CUSTOMER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        Quotes.QuoteView accepted = quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(),
                Map.of(seen.lines().getFirst().id(), seen.lines().getFirst().cartons())));
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null));
    }

    private Quotes.QuoteView draft() {
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(cupSku, 10, List.of(new Quotes.Tier(1, new BigDecimal("3000"))))));
        return drawnQuotes.create(sales, customer, draft);
    }

    /** {@code designCartonsChoice} as triples: a design, its cartons, and REPLACE / ADD or null. */
    private ResultActions askMerge(Quotes.QuoteView quote, long version, Object... designCartonsChoice)
            throws Exception {
        return askMergeInto(quote.id(), version, designCartonsChoice);
    }

    /** {@link #askMerge} naming the quote by its id only (a supplement's, for the deal of an unsigned order). */
    private ResultActions askMergeInto(UUID quoteId, long version, Object... designCartonsChoice)
            throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i + 2 < designCartonsChoice.length; i += 3) {
            if (!lines.isEmpty()) {
                lines.append(',');
            }
            lines.append("{\"designId\":\"").append(designCartonsChoice[i]).append("\",\"cartons\":")
                    .append(designCartonsChoice[i + 1]);
            if (designCartonsChoice[i + 2] != null) {
                lines.append(",\"whenAlreadyAsked\":\"").append(designCartonsChoice[i + 2]).append('"');
            }
            lines.append('}');
        }
        String body = "{\"lines\":[" + lines + "],\"deliveryAddressId\":\"" + address
                + "\",\"destination\":{\"kind\":\"MERGE\",\"quoteId\":\"" + quoteId
                + "\",\"quoteVersion\":" + version + "}}";
        return http.asCustomer(account, post("/api/v1/design-projects/" + project + "/quote-request-lines")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions absorb(UUID quote, UUID request, long version) throws Exception {
        return http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + quote + "/merge-asks/" + request
                + "/absorption").contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + version + "}"));
    }

    private ResultActions decline(UUID quote, UUID request, String reason) throws Exception {
        return http.asRole(Role.SALES_STAFF, salesId, post("/api/v1/quotes/" + quote + "/merge-asks/" + request
                + "/decline").contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"" + reason + "\"}"));
    }

    private CustomerSkuRows.Issued approved() {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ?, owner_user_id = ? "
                + "WHERE id = ?", project, account, design));
        return issued;
    }

    private static Map<String, Integer> cartons(Quotes.QuoteView quote) {
        return quote.lines().stream().collect(Collectors.toMap(Quotes.LineView::sku, Quotes.LineView::cartons));
    }

    private String column(UUID request, String name) {
        return jdbc.queryForObject("SELECT " + name + "::text FROM design.design_project_quote_request WHERE id = ?",
                String.class, request);
    }

    /** The project history's entries of the ask decided as {@code outcome}. */
    private long decisions(UUID request, String outcome) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_project_event WHERE project_id = ? AND notes "
                + "LIKE ?", Long.class, project, "Merge ask " + request + " " + outcome + "%");
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }
}
