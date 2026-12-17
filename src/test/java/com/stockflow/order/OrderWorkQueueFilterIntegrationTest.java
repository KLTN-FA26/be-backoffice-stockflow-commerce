package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens §C-Q in the order module (Q-1, Q-2, Q-5 to Q-8): {@code responsibleToMe} keeps the rows of the customers
 * the caller owns or covers today (QUYET-DINH B4), over HTTP with the real security chain, against rows as the order
 * module leaves them.
 *
 * <p>Who asks: the owner of {@code mine}; a stand-in whose cover of the owner is in force today; a former stand-in
 * whose cover ended three days ago; another salesperson, owner of {@code theirs}; a manager (a holder of
 * {@code customer-sales-owners:UPDATE}, who answers for no customer in particular - a system administrator where the
 * Sales Manager does not hold the list's permission). The salespeople are new, so their reach is exactly the
 * customers made here: a list with {@code responsibleToMe=true} holds this class's rows and nothing else of the
 * shared database.</p>
 *
 * <p>A caller who answers for no customer gets an empty page without the list's query being run: the query layer
 * refuses an empty set of customers ({@code IllegalArgumentException}, a 500), so the manager's 200 with nothing in it
 * shows the service answered without a read.</p>
 *
 * <p>Rows are drawn up through the services ({@link Quotes}, {@link SalesContracts} via {@link ConfirmedOrders});
 * what only another actor or a later step would write - the customer's answer to a quote, a customer's cancellation
 * request, a return, a shipment brought back - is written by SQL, the cross-module rows with
 * {@code session_replication_role = replica} as {@code ReturnReceiptVoucherHttpTest} does.</p>
 */
@SecuredProductionReceiptTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderWorkQueueFilterIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;
    @Autowired SalesContracts contracts;
    @Autowired Clock clock;

    private SecuredMvc http;
    private LocalDate today;

    // Who asks.
    private UUID owner;
    private UUID standIn;
    private UUID formerStandIn;
    private UUID otherSale;
    private UUID manager;
    private UUID admin;
    private UUID newOwner;

    // Whose.
    private UUID mine;
    private UUID theirs;

    // Quotes.
    private UUID quotePriceReview;
    private UUID quoteChanges;
    private UUID quoteAccepted;
    private UUID quoteExpiring;
    private UUID quoteAfterTheWindow;
    private UUID theirQuoteChanges;
    private UUID theirQuoteExpiring;

    // Contracts.
    private UUID contractRejected;
    private UUID contractSent;
    private UUID contractCustomerSigned;
    private UUID theirContractSent;
    private UUID handedOverContract;

    // Orders, cancellation requests, delivery failure cases, returns.
    private UUID cancellationDraft;
    private UUID cancellationSent;
    private UUID theirCancellation;
    private UUID caseOpen;
    private UUID caseClosed;
    private UUID theirCaseOpen;
    private UUID returnRequested;
    private UUID returnAwaiting;
    private UUID returnRejected;
    private UUID theirReturn;

    @BeforeAll
    void world() {
        today = BusinessCalendar.date(clock.instant());
        SalesOwners people = new SalesOwners(context);
        ConfirmedOrders ours = new ConfirmedOrders(context);
        ConfirmedOrders others = new ConfirmedOrders(context);
        owner = ours.sales().userId();
        otherSale = others.sales().userId();
        standIn = people.salesperson();
        formerStandIn = people.salesperson();
        newOwner = people.salesperson();
        manager = people.account("SALES_MANAGER");
        admin = people.account("SYSTEM_ADMIN");

        mine = customer();
        theirs = customer();
        ours.ownCustomer(mine);
        others.ownCustomer(theirs);
        people.cover(owner, standIn, today);
        coverEnded(owner, formerStandIn);

        CustomerSkuRows.Issued mySku = CustomerSkuRows.issue(jdbc, tx, entityManager, mine, 10);
        CustomerSkuRows.Issued theirSku = CustomerSkuRows.issue(jdbc, tx, entityManager, theirs, 10);

        // Q-1: a draft waiting for its prices, the customer's two answers, a quote expiring on the last day of the
        // tile's window and one valid until the first moment after it.
        quotePriceReview = quote(ours.sales(), mine, mySku, at(today.plusDays(20), 12));
        sql("UPDATE ordering.quote SET price_review = 'PENDING' WHERE id = ?", quotePriceReview);
        quoteChanges = answered(quote(ours.sales(), mine, mySku, at(today.plusDays(20), 12)), "CHANGES_REQUESTED");
        quoteAccepted = answered(quote(ours.sales(), mine, mySku, at(today.plusDays(20), 12)), "ACCEPTED");
        quoteExpiring = sent(quote(ours.sales(), mine, mySku, at(today.plusDays(3), 23).plusSeconds(59 * 60)));
        quoteAfterTheWindow = sent(quote(ours.sales(), mine, mySku,
                today.plusDays(4).atStartOfDay(BusinessCalendar.ZONE).toInstant()));
        theirQuoteChanges = answered(quote(others.sales(), theirs, theirSku, at(today.plusDays(20), 12)),
                "CHANGES_REQUESTED");
        theirQuoteExpiring = sent(quote(others.sales(), theirs, theirSku, at(today.plusDays(2), 12)));

        // Q-2: a draft whose terms the manager refused, one sent, one the customer signed; the other Sale's sent one.
        UUID orderDraft = ours.draft(mine, List.of(ConfirmedOrders.Line.cartons(mySku, 2, 10_000)));
        contractRejected = drawUp(ours, orderDraft);
        sql("""
                UPDATE ordering.sales_contract SET non_standard_terms = TRUE, terms_review = 'REJECTED',
                       terms_review_note = 'Dieu khoan phat qua cao', terms_review_requested_by = ?,
                       terms_review_requested_at = NOW(), terms_reviewed_by = ?, terms_reviewed_at = NOW()
                 WHERE id = ?""", owner, manager, contractRejected);
        UUID orderSent = ours.draft(mine, List.of(ConfirmedOrders.Line.cartons(mySku, 2, 10_000)));
        contractSent = ours.send(orderSent, ConfirmedOrders.paidOnSigning(), 1).id();
        UUID orderSigned = ours.draft(mine, List.of(ConfirmedOrders.Line.cartons(mySku, 2, 10_000)));
        contractCustomerSigned = ours.send(orderSigned, ConfirmedOrders.paidOnSigning(), 1).id();
        // sent_at is the application's clock, NOW() the database's: never before it (ck_sales_contract_customer_signed),
        // whichever clock runs ahead on this machine.
        sql("UPDATE ordering.sales_contract SET status = 'CUSTOMER_SIGNED', customer_signed_at = GREATEST(NOW(), "
                + "sent_at) WHERE id = ?",
                contractCustomerSigned);
        UUID theirOrder = others.draft(theirs, List.of(ConfirmedOrders.Line.cartons(theirSku, 2, 10_000)));
        theirContractSent = others.send(theirOrder, ConfirmedOrders.paidOnSigning(), 1).id();

        // Q-2, BR-26 against B4: a customer the owner handed over after its contract was sent.
        UUID handed = customer();
        CustomerSkuRows.Issued handedSku = CustomerSkuRows.issue(jdbc, tx, entityManager, handed, 10);
        UUID handedOrder = ours.draft(handed, List.of(ConfirmedOrders.Line.cartons(handedSku, 2, 10_000)));
        handedOverContract = ours.send(handedOrder, ConfirmedOrders.paidOnSigning(), 1).id();
        people.own(handed, newOwner);

        // Q-5: the customers' cancellation requests.
        cancellationDraft = cancellationRequest(orderDraft);
        cancellationSent = cancellationRequest(orderSent);
        theirCancellation = cancellationRequest(theirOrder);

        // Q-6, Q-7: shipments brought back - one waiting for Sales, one closed - and the other Sale's.
        UUID caseOrder = ours.draft(mine, List.of(ConfirmedOrders.Line.cartons(mySku, 2, 10_000)));
        UUID theirCaseOrder = others.draft(theirs, List.of(ConfirmedOrders.Line.cartons(theirSku, 2, 10_000)));
        caseOpen = deliveryFailure(caseOrder, false);
        caseClosed = deliveryFailure(caseOrder, true);
        theirCaseOpen = deliveryFailure(theirCaseOrder, false);

        // Q-8: returns open at two steps, one refused, and the other Sale's.
        returnRequested = returnRequest(caseOrder, "REQUESTED");
        returnAwaiting = returnRequest(orderSent, "AWAITING_RETURN");
        returnRejected = returnRequest(orderSigned, "REJECTED");
        theirReturn = returnRequest(theirCaseOrder, "REQUESTED");
    }

    @BeforeEach
    void signIn() {
        http = new SecuredMvc(mvc, decoder);
    }

    // ---------------------------------------------------------------------------------------------- Q-1 quotes

    @Test
    @DisplayName("flow audit L4: GET /orders?responsibleToMe&awaitingShippingWarehouse is the Sales row \"Đơn đã xác "
            + "nhận, cần chọn kho xuất\": each Sale their own customers' confirmed orders with no warehouse")
    void ordersAwaitingTheirWarehouse() throws Exception {
        // Salespeople and customers of their own, so the other lists of this class keep exactly their rows.
        ConfirmedOrders first = new ConfirmedOrders(context);
        ConfirmedOrders second = new ConfirmedOrders(context);
        UUID firstCustomer = customer();
        UUID secondCustomer = customer();
        CustomerSkuRows.Issued firstSku = CustomerSkuRows.issue(jdbc, tx, entityManager, firstCustomer, 10);
        CustomerSkuRows.Issued secondSku = CustomerSkuRows.issue(jdbc, tx, entityManager, secondCustomer, 10);
        UUID awaiting = first.confirmed(firstCustomer, ConfirmedOrders.Line.cartons(firstSku, 2, 10_000)).orderId();
        UUID unpaid = first.signed(firstCustomer, ConfirmedOrders.Line.cartons(firstSku, 2, 10_000)).orderId();
        UUID theirs = second.confirmed(secondCustomer, ConfirmedOrders.Line.cartons(secondSku, 2, 10_000))
                .orderId();
        Map<String, List<String>> row = Map.of("responsibleToMe", List.of("true"),
                "awaitingShippingWarehouse", List.of("true"));

        // CustomerSkuRows.issue leaves a confirmed order of the SKU's history too (no warehouse): it is listed as well.
        assertThat(rows(Role.SALES_STAFF, first.sales().userId(), "/api/v1/orders", "orderId", row))
                .contains(awaiting.toString()).doesNotContain(unpaid.toString(), theirs.toString());
        assertThat(rows(Role.SALES_STAFF, second.sales().userId(), "/api/v1/orders", "orderId", row))
                .contains(theirs.toString()).doesNotContain(awaiting.toString(), unpaid.toString());
        assertThat(rows(Role.SALES_STAFF, first.sales().userId(), "/api/v1/orders", "orderId", mine()))
                .as("without the new filter: the unpaid order too").contains(awaiting.toString(), unpaid.toString());
    }

    @Test
    @DisplayName("Q-1 quotes responsibleToMe: the owner and the stand-in in force see the owner's customer's quotes, the "
            + "stand-in whose cover ended and the other Sale do not, a manager sees none; the status counts agree")
    void quotesResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(quotePriceReview, quoteChanges, quoteAccepted, quoteExpiring, quoteAfterTheWindow);

        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, "/api/v1/quotes", "id", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, "/api/v1/quotes", "id", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, "/api/v1/quotes", "id", mine()))
                .isEqualTo(ids(theirQuoteChanges, theirQuoteExpiring));
        assertThat(rows(Role.SALES_MANAGER, manager, "/api/v1/quotes", "id", mine())).isEmpty();

        assertThat(statusCounts(Role.SALES_STAFF, owner, mine()).path("total").asLong()).isEqualTo(5);
        assertThat(statusCounts(Role.SALES_STAFF, standIn, mine()).path("total").asLong()).isEqualTo(5);
        assertThat(statusCounts(Role.SALES_STAFF, formerStandIn, mine()).path("total").asLong()).isZero();
        assertThat(statusCounts(Role.SALES_STAFF, otherSale, mine()).path("total").asLong()).isEqualTo(2);
        JsonNode managers = statusCounts(Role.SALES_MANAGER, manager, mine());
        assertThat(managers.path("total").asLong()).isZero();
        assertThat(managers.path("byStatus").path("SENT").asLong()).as("every status still listed, at zero").isZero();

        // Without the flag, the list is not narrowed: the other Sale's quotes are there too.
        assertThat(rows(Role.SALES_MANAGER, manager, "/api/v1/quotes", "id",
                Map.of("customerId", List.of(theirs.toString()))))
                .isEqualTo(ids(theirQuoteChanges, theirQuoteExpiring));
    }

    @Test
    @DisplayName("Q-1 validUntilTo is a whole business day: a quote valid until 23:59 of that day is kept, one valid "
            + "until 00:00 of the next is not, and the day before keeps neither")
    void quotesValidUntilToKeepsItsWholeDayAndNotTheNext() throws Exception {
        Map<String, List<String>> lastDay = Map.of("status", List.of("SENT"),
                "validUntilTo", List.of(today.plusDays(3).toString()), "responsibleToMe", List.of("true"));
        Map<String, List<String>> dayBefore = Map.of("status", List.of("SENT"),
                "validUntilTo", List.of(today.plusDays(2).toString()), "responsibleToMe", List.of("true"));
        Map<String, List<String>> nextDay = Map.of("status", List.of("SENT"),
                "validUntilTo", List.of(today.plusDays(4).toString()), "responsibleToMe", List.of("true"));

        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", lastDay)).isEqualTo(ids(quoteExpiring));
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", dayBefore)).isEmpty();
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", nextDay))
                .isEqualTo(ids(quoteExpiring, quoteAfterTheWindow));
        assertThat(statusCounts(Role.SALES_STAFF, owner, lastDay).path("byStatus").path("SENT").asLong()).isEqualTo(1);
        assertThat(statusCounts(Role.SALES_STAFF, owner, dayBefore).path("byStatus").path("SENT").asLong()).isZero();
        assertThat(rows(Role.SALES_STAFF, otherSale, "/api/v1/quotes", "id", dayBefore))
                .as("the other Sale's quote expiring the day after tomorrow").isEqualTo(ids(theirQuoteExpiring));
    }

    @Test
    @DisplayName("Q-1 tiles - count equals list: CHANGES_REQUESTED, ACCEPTED, SENT within three days (each with "
            + "responsibleToMe) and priceReview=PENDING: size=1 totalElements and the status counts equal the rows")
    void quoteTilesCountEqualsList() throws Exception {
        Map<String, List<String>> changes = Map.of("status", List.of("CHANGES_REQUESTED"),
                "responsibleToMe", List.of("true"));
        Map<String, List<String>> accepted = Map.of("status", List.of("ACCEPTED"), "responsibleToMe", List.of("true"));
        Map<String, List<String>> expiring = Map.of("status", List.of("SENT"),
                "validUntilTo", List.of(today.plusDays(3).toString()), "responsibleToMe", List.of("true"));

        assertTile(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", changes, ids(quoteChanges));
        assertTile(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", accepted, ids(quoteAccepted));
        assertTile(Role.SALES_STAFF, owner, "/api/v1/quotes", "id", expiring, ids(quoteExpiring));
        assertThat(statusCounts(Role.SALES_STAFF, owner, changes).path("byStatus").path("CHANGES_REQUESTED").asLong())
                .isEqualTo(1);
        assertThat(statusCounts(Role.SALES_STAFF, owner, accepted).path("byStatus").path("ACCEPTED").asLong())
                .isEqualTo(1);
        assertThat(statusCounts(Role.SALES_STAFF, owner, expiring).path("byStatus").path("SENT").asLong())
                .isEqualTo(1);

        // The manager's tile counts every customer's drafts waiting for their prices.
        Map<String, List<String>> pending = Map.of("priceReview", List.of("PENDING"));
        Set<String> waiting = rows(Role.SALES_MANAGER, manager, "/api/v1/quotes", "id", pending);
        assertThat(waiting).contains(quotePriceReview.toString());
        assertThat(total(Role.SALES_MANAGER, manager, "/api/v1/quotes", pending)).isEqualTo(waiting.size());
        assertThat(statusCounts(Role.SALES_MANAGER, manager, pending).path("priceReviewPending").asLong())
                .isEqualTo(waiting.size());
    }

    // ---------------------------------------------------------------------------------------------- Q-2 contracts

    @Test
    @DisplayName("Q-2 contracts responsibleToMe: the owner and the stand-in in force see the contracts of the owner's "
            + "customer's orders, the stand-in whose cover ended and the other Sale do not, a manager sees none")
    void contractsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(contractRejected, contractSent, contractCustomerSigned);

        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, "/api/v1/sales-contracts", "contractId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, "/api/v1/sales-contracts", "contractId", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, "/api/v1/sales-contracts", "contractId", mine()))
                .isEqualTo(ids(theirContractSent));
        assertThat(rows(Role.SALES_MANAGER, manager, "/api/v1/sales-contracts", "contractId", mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-2 responsibleToMe follows the customer's owner today, mine keeps the owner recorded when the "
            + "contract was drawn up (14 BR-26): a handed-over customer's contract moves to the new owner's queue only")
    void contractsResponsibleToMeIsIndependentOfMine() throws Exception {
        Map<String, List<String>> sentMine = Map.of("status", List.of("SENT"), "responsibleToMe", List.of("true"));
        Map<String, List<String>> sentSnapshot = Map.of("status", List.of("SENT"), "mine", List.of("true"));
        Map<String, List<String>> sentBoth = Map.of("status", List.of("SENT"), "mine", List.of("true"),
                "responsibleToMe", List.of("true"));

        assertThat(rows(Role.SALES_STAFF, newOwner, "/api/v1/sales-contracts", "contractId", sentMine))
                .isEqualTo(ids(handedOverContract));
        assertThat(rows(Role.SALES_STAFF, newOwner, "/api/v1/sales-contracts", "contractId", sentSnapshot)).isEmpty();
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", sentMine))
                .isEqualTo(ids(contractSent));
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", sentSnapshot))
                .contains(contractSent.toString(), handedOverContract.toString());
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", sentBoth))
                .as("both filters apply together").isEqualTo(ids(contractSent));
    }

    @Test
    @DisplayName("Q-2 tiles - count equals list: DRAFT with termsReview=REJECTED, SENT, CUSTOMER_SIGNED, each with "
            + "responsibleToMe")
    void contractTilesCountEqualsList() throws Exception {
        assertTile(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", Map.of("status", List.of("DRAFT"),
                "termsReview", List.of("REJECTED"), "responsibleToMe", List.of("true")), ids(contractRejected));
        assertTile(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId", Map.of("status", List.of("SENT"),
                "responsibleToMe", List.of("true")), ids(contractSent));
        assertTile(Role.SALES_STAFF, owner, "/api/v1/sales-contracts", "contractId",
                Map.of("status", List.of("CUSTOMER_SIGNED"), "responsibleToMe", List.of("true")),
                ids(contractCustomerSigned));
    }

    // ---------------------------------------------------------------------------------------------- Q-5 cancellations

    @Test
    @DisplayName("Q-5 cancellation requests responsibleToMe: the owner and the stand-in in force see the requests on "
            + "the owner's customer's orders, the stand-in whose cover ended and the other Sale do not, a manager "
            + "(system administrator: the Sales Manager does not read the queue) sees none")
    void cancellationsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        String path = "/api/v1/orders/cancellation-requests";
        Set<String> ours = ids(cancellationDraft, cancellationSent);

        assertThat(rows(Role.SALES_STAFF, owner, path, "requestId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, path, "requestId", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, path, "requestId", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, path, "requestId", mine())).isEqualTo(ids(theirCancellation));
        assertThat(rows(Role.SYSTEM_ADMIN, admin, path, "requestId", mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-5 customerId keeps the requests on that customer's orders, whoever asks; with responsibleToMe both "
            + "apply")
    void cancellationsCustomerIdKeepsThatCustomersRequests() throws Exception {
        String path = "/api/v1/orders/cancellation-requests";

        assertThat(rows(Role.SALES_STAFF, otherSale, path, "requestId", Map.of("customerId", List.of(mine.toString()))))
                .isEqualTo(ids(cancellationDraft, cancellationSent));
        assertThat(rows(Role.SALES_STAFF, otherSale, path, "requestId", Map.of("customerId", List.of(mine.toString()),
                "responsibleToMe", List.of("true")))).isEmpty();
        assertThat(rows(Role.SALES_STAFF, owner, path, "requestId", Map.of("customerId", List.of(mine.toString()),
                "responsibleToMe", List.of("true")))).isEqualTo(ids(cancellationDraft, cancellationSent));
    }

    @Test
    @DisplayName("Q-5 tile - count equals list: status=PENDING&responsibleToMe=true")
    void cancellationTileCountEqualsList() throws Exception {
        assertTile(Role.SALES_STAFF, owner, "/api/v1/orders/cancellation-requests", "requestId",
                Map.of("status", List.of("PENDING"), "responsibleToMe", List.of("true")),
                ids(cancellationDraft, cancellationSent));
    }

    // ---------------------------------------------------------------------------------------------- Q-6, Q-7

    @Test
    @DisplayName("Q-6 delivery failures responsibleToMe: the owner and the stand-in in force see the cases of the "
            + "owner's customer's orders, the stand-in whose cover ended and the other Sale do not, a manager sees "
            + "none; Q-7 counts what each list holds")
    void deliveryFailuresResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(caseOpen, caseClosed);

        assertThat(failures(Role.SALES_STAFF, owner, mine())).isEqualTo(ours);
        assertThat(failures(Role.SALES_STAFF, standIn, mine())).isEqualTo(ours);
        assertThat(failures(Role.SALES_STAFF, formerStandIn, mine())).isEmpty();
        assertThat(failures(Role.SALES_STAFF, otherSale, mine())).isEqualTo(ids(theirCaseOpen));
        assertThat(failures(Role.SALES_MANAGER, manager, mine())).isEmpty();

        assertThat(failureCount(Role.SALES_STAFF, owner, mine())).isEqualTo(2);
        assertThat(failureCount(Role.SALES_STAFF, standIn, mine())).isEqualTo(2);
        assertThat(failureCount(Role.SALES_STAFF, formerStandIn, mine())).isZero();
        assertThat(failureCount(Role.SALES_STAFF, otherSale, mine())).isEqualTo(1);
        assertThat(failureCount(Role.SALES_MANAGER, manager, mine())).isZero();
    }

    @Test
    @DisplayName("Q-7 count equals Q-6 list size for the same params: status=OPEN&responsibleToMe=true (the tile), "
            + "responsibleToMe alone, status=CANCELLED&responsibleToMe=true")
    void deliveryFailureCountEqualsListSize() throws Exception {
        Map<String, List<String>> open = Map.of("status", List.of("OPEN"), "responsibleToMe", List.of("true"));
        Map<String, List<String>> closed = Map.of("status", List.of("CANCELLED"), "responsibleToMe", List.of("true"));

        assertThat(failures(Role.SALES_STAFF, owner, open)).isEqualTo(ids(caseOpen));
        assertThat(failureCount(Role.SALES_STAFF, owner, open)).isEqualTo(1);
        for (Map<String, List<String>> params : List.of(open, mine(), closed)) {
            for (UUID caller : List.of(owner, standIn, formerStandIn, otherSale)) {
                assertThat(failureCount(Role.SALES_STAFF, caller, params)).as(params + " for " + caller)
                        .isEqualTo(failures(Role.SALES_STAFF, caller, params).size());
            }
        }
    }

    @Test
    @DisplayName("Q-7 has Q-6's guard: sales-orders:READ in the back office - a warehouse staff account (no grant) "
            + "and a portal customer are 403 on both")
    void deliveryFailureCountHasTheListsGuard() throws Exception {
        UUID warehouseStaff = new SalesOwners(context).account("WAREHOUSE_STAFF");
        UUID portal = new SalesOwners(context).account("CUSTOMER");
        for (String path : List.of("/api/v1/orders/delivery-failures", "/api/v1/orders/delivery-failures/count")) {
            http.asRole(Role.WAREHOUSE_STAFF, warehouseStaff, get(path)).andExpect(status().isForbidden());
            http.asRole(Role.CUSTOMER, portal, get(path)).andExpect(status().isForbidden());
            http.asRole(Role.SALES_STAFF, owner, get(path)).andExpect(status().isOk());
        }
    }

    // ---------------------------------------------------------------------------------------------- Q-8 returns

    @Test
    @DisplayName("Q-8 returns responsibleToMe: the owner and the stand-in in force see the owner's customer's returns, "
            + "the stand-in whose cover ended and the other Sale do not, a manager (system administrator: the Sales "
            + "Manager does not read returns) sees none")
    void returnsResponsibleToMeFollowsOwnerAndCoverOfToday() throws Exception {
        Set<String> ours = ids(returnRequested, returnAwaiting, returnRejected);

        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/returns", "id", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, standIn, "/api/v1/returns", "id", mine())).isEqualTo(ours);
        assertThat(rows(Role.SALES_STAFF, formerStandIn, "/api/v1/returns", "id", mine())).isEmpty();
        assertThat(rows(Role.SALES_STAFF, otherSale, "/api/v1/returns", "id", mine())).isEqualTo(ids(theirReturn));
        assertThat(rows(Role.SYSTEM_ADMIN, admin, "/api/v1/returns", "id", mine())).isEmpty();
    }

    @Test
    @DisplayName("Q-8 tile - count equals list: the open statuses as ONE comma-separated value (the count call) and as "
            + "a repeated parameter (the list) bind to the same list of statuses")
    void returnTileCommaSeparatedAndRepeatedStatusesBindAlike() throws Exception {
        List<String> open = List.of("REQUESTED", "AWAITING_RETURN", "RECEIVED", "SETTLEMENT_PENDING");
        Map<String, List<String>> repeated = Map.of("status", open, "responsibleToMe", List.of("true"));
        Map<String, List<String>> commaSeparated = Map.of("status", List.of(String.join(",", open)),
                "responsibleToMe", List.of("true"));

        Set<String> listed = rows(Role.SALES_STAFF, owner, "/api/v1/returns", "id", repeated);
        assertThat(listed).isEqualTo(ids(returnRequested, returnAwaiting));
        assertThat(rows(Role.SALES_STAFF, owner, "/api/v1/returns", "id", commaSeparated)).isEqualTo(listed);
        assertThat(total(Role.SALES_STAFF, owner, "/api/v1/returns", commaSeparated)).isEqualTo(listed.size());
        assertTile(Role.SALES_STAFF, owner, "/api/v1/returns", "id", repeated, listed);
    }

    // ---------------------------------------------------------------------------------------------- reading

    private static Map<String, List<String>> mine() {
        return Map.of("responsibleToMe", List.of("true"));
    }

    private static Set<String> ids(UUID... ids) {
        Set<String> all = new LinkedHashSet<>();
        for (UUID id : ids) {
            all.add(id.toString());
        }
        return all;
    }

    /** A tile: {@code size=1}'s totalElements is the number of rows an unpaged read finds, and these are they. */
    private void assertTile(Role role, UUID user, String path, String idField, Map<String, List<String>> params,
                            Set<String> expected) throws Exception {
        Set<String> listed = rows(role, user, path, idField, params);
        assertThat(listed).as(path + " " + params).isEqualTo(expected);
        assertThat(total(role, user, path, params)).as("count of " + path + " " + params).isEqualTo(listed.size());
    }

    /** Every row of the list, page after page of the largest size. */
    private Set<String> rows(Role role, UUID user, String path, String idField, Map<String, List<String>> params)
            throws Exception {
        Set<String> found = new LinkedHashSet<>();
        int page = 0;
        JsonNode data;
        do {
            data = read(role, user, with(get(path), params).param("page", String.valueOf(page++))
                    .param("size", "200"));
            data.path("items").forEach(item -> found.add(item.path(idField).asText()));
        } while (data.path("hasNext").asBoolean());
        return found;
    }

    private long total(Role role, UUID user, String path, Map<String, List<String>> params) throws Exception {
        return read(role, user, with(get(path), params).param("size", "1")).path("totalElements").asLong();
    }

    private JsonNode statusCounts(Role role, UUID user, Map<String, List<String>> params) throws Exception {
        return read(role, user, with(get("/api/v1/quotes/status-counts"), params));
    }

    private Set<String> failures(Role role, UUID user, Map<String, List<String>> params) throws Exception {
        Set<String> found = new LinkedHashSet<>();
        read(role, user, with(get("/api/v1/orders/delivery-failures"), params).param("limit", "200"))
                .forEach(item -> found.add(item.path("caseId").asText()));
        return found;
    }

    private long failureCount(Role role, UUID user, Map<String, List<String>> params) throws Exception {
        return read(role, user, with(get("/api/v1/orders/delivery-failures/count"), params)).path("count").asLong();
    }

    private static MockHttpServletRequestBuilder with(MockHttpServletRequestBuilder request,
                                                      Map<String, List<String>> params) {
        params.forEach((name, values) -> request.param(name, values.toArray(String[]::new)));
        return request;
    }

    private JsonNode read(Role role, UUID user, MockHttpServletRequestBuilder request) throws Exception {
        String body = http.asRole(role, user, request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data");
    }

    // ---------------------------------------------------------------------------------------------- the world

    private UUID customer() {
        return tx.execute(s -> ReferenceRows.customer(entityManager));
    }

    /** {@code standIn} covered for {@code owner} from five days ago to three days ago: no longer in force. */
    private void coverEnded(UUID absent, UUID standIn) {
        sql("""
                INSERT INTO identity.staff_cover (id, user_id, cover_user_id, from_date, to_date, reason, status,
                                                  arranged_by, version, created_at)
                VALUES (?, ?, ?, ?, ?, 'test', 'ACTIVE', ?, 0, NOW())""", Identifiers.newId(), absent, standIn,
                today.minusDays(5), today.minusDays(3), absent);
    }

    private static Instant at(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(BusinessCalendar.ZONE).toInstant();
    }

    /** A DRAFT quote of three cartons of {@code sku}, drawn up by {@code sales} through {@link Quotes}. */
    private UUID quote(CurrentUser sales, UUID customerId, CustomerSkuRows.Issued sku, Instant validUntil) {
        Quotes.Draft draft = new Quotes.Draft(validUntil, null, List.of(new Quotes.Line(sku.sku(), 3,
                List.of(new Quotes.Tier(1, new BigDecimal("9000"))))));
        // Made sendable (address, warehouse, batches, surcharges: VC-2, VC-7, VC-9, VC-10), because sent() moves it to
        // SENT in SQL and tg_quote_send_ready refuses a quote without them.
        UUID id = WithCurrentUser.call(sales, DataScope.ALL, () -> new com.stockflow.support.SendableQuotes(quotes,
                freightBudgets, freightCustomers).ready(sales, quotes.create(sales,
                com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId, draft)))).id();
        drafters.put(id, sales);
        return id;
    }

    /** Who drew each quote up, so {@link #sent} sends it as them. */
    private final java.util.Map<UUID, CurrentUser> drafters = new java.util.HashMap<>();

    /**
     * The quote as sent by its salesperson, through {@link Quotes#send}: a sent quote carries the band of each price
     * break (B2.3, tg_quote_send_ready), which only the send takes. The SKU gets a cost its price is above, if it has
     * none.
     */
    private UUID sent(UUID quoteId) {
        CurrentUser sales = drafters.get(quoteId);
        WithCurrentUser.call(sales, DataScope.ALL, () -> new com.stockflow.support.SendableQuotes(quotes,
                freightBudgets, freightCustomers, jdbc, tx, entityManager).send(sales, quoteId,
                quotes.get(sales, quoteId).version()));
        return quoteId;
    }

    /** The quote sent, then answered by the customer: ACCEPTED or CHANGES_REQUESTED. */
    private UUID answered(UUID quoteId, String answer) {
        sent(quoteId);
        sql("""
                UPDATE ordering.quote SET status = ?, responded_at = NOW(), responded_by = sales_owner_id,
                       customer_feedback = CASE WHEN ? = 'CHANGES_REQUESTED' THEN 'Giam gia them' END
                 WHERE id = ?""", answer, answer, quoteId);
        return quoteId;
    }

    /** The order's contract drawn up as {@link ConfirmedOrders#send} draws it, and left a DRAFT. */
    private UUID drawUp(ConfirmedOrders fixture, UUID orderId) {
        UUID customerId = jdbc.queryForObject("SELECT customer_id FROM ordering.customer_order WHERE id = ?",
                UUID.class, orderId);
        fixture.legalProfile(customerId);
        fixture.ownCustomer(customerId);
        List<SalesContracts.BatchLine> lines = jdbc.queryForList(
                "SELECT id, cartons FROM ordering.order_line WHERE order_id = ? ORDER BY id", orderId).stream()
                .map(row -> new SalesContracts.BatchLine((UUID) row.get("id"), ((Number) row.get("cartons")).intValue()))
                .toList();
        List<SalesContracts.Batch> schedule = List.of(new SalesContracts.Batch(today, today.plusDays(2), lines));
        CurrentUser sales = fixture.sales();
        return WithCurrentUser.call(sales, DataScope.ALL, () -> contracts.create(sales, orderId,
                new SalesContracts.Draft(null, schedule, ConfirmedOrders.paidOnSigning()))).id();
    }

    /** A customer's PENDING cancellation request on the order. */
    private UUID cancellationRequest(UUID orderId) {
        UUID id = Identifiers.newId();
        sql("""
                INSERT INTO ordering.order_cancellation_request (id, order_id, requested_by, reason_code, note,
                                                                requested_at, status, version, created_at)
                VALUES (?, ?, ?, 'CUSTOMER_REQUEST', 'Khach doi y', NOW(), 'PENDING', 0, NOW())""", id, orderId,
                owner);
        return id;
    }

    /**
     * A shipment of the order the carrier brought back, received on a closed return receipt at HCM, and its case:
     * OPEN, or CANCELLED by the owner. The shipment, its fulfillment row and the receipt are other steps' and other
     * modules' rows, written as they leave them with the triggers off (the qa script 90's fixtures).
     */
    private UUID deliveryFailure(UUID orderId, boolean closed) {
        UUID shipment = Identifiers.newId();
        UUID receipt = Identifiers.newId();
        UUID id = Identifiers.newId();
        String receiptNumber = "RR-WQ-" + receipt.toString().substring(24).toUpperCase();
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
                    "WQ-" + shipment.toString().substring(24), DemoData.WAREHOUSE_HCM);
            jdbc.update("""
                    INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at,
                        received_by, confirmed_at, confirmed_by, closed_at, receipt_type, customer_order_id,
                        return_shipment_id, quarantine_location_id)
                    VALUES (?, ?, ?, 'CLOSED', NOW(), ?, NOW(), ?, NOW(), 'RETURN', ?, ?,
                            (SELECT id FROM warehouse.storage_location WHERE location_code = 'HCM-QC01'))""",
                    receipt, receiptNumber, DemoData.WAREHOUSE_HCM, owner, owner, orderId, shipment);
            jdbc.update("""
                    INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, receipt_id, receipt_number,
                        warehouse_id, failure_reason, status, opened_at, goods_back_at, decided_by, decided_at,
                        decision_note, closed_at, closed_by)
                    VALUES (?, ?, ?, ?, ?, ?, 'REFUSED', ?, NOW(), NOW(), ?, ?, ?, ?, ?)""", id, orderId, shipment, receipt,
                    receiptNumber, DemoData.WAREHOUSE_HCM, closed ? "CANCELLED" : "OPEN", closed ? owner : null,
                    closed ? java.sql.Timestamp.from(Instant.now()) : null, closed ? "Khach khong nhan nua" : null,
                    closed ? java.sql.Timestamp.from(Instant.now()) : null, closed ? owner : null);
        });
        return id;
    }

    /** A return of the order on the portal: REQUESTED, AWAITING_RETURN (approved) or REJECTED. */
    private UUID returnRequest(UUID orderId, String status) {
        UUID id = Identifiers.newId();
        boolean decided = !"REQUESTED".equals(status);
        boolean awaiting = "AWAITING_RETURN".equals(status);
        boolean rejected = "REJECTED".equals(status);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO ordering.return_request (id, rma_number, order_id, customer_id, status, reason_code,
                        requested_at, order_number, request_id, channel, requested_by, return_required,
                        return_deadline, decided_by, decided_at, rejection_reason, closed_at)
                    SELECT ?, ?, o.id, o.customer_id, ?, 'PRINT_DEFECT', NOW(), o.order_number, ?, 'PORTAL', ?,
                           ?, ?, ?, ?, ?, ?
                      FROM ordering.customer_order o WHERE o.id = ?""", id,
                    "RMA-WQ-" + id.toString().substring(24).toUpperCase(), status, UUID.randomUUID(), owner,
                    awaiting ? Boolean.TRUE : (rejected ? Boolean.FALSE : null),
                    awaiting ? java.sql.Timestamp.from(Instant.now().plusSeconds(14 * 86_400L)) : null,
                    decided ? owner : null, decided ? java.sql.Timestamp.from(Instant.now()) : null,
                    rejected ? "Loi do van chuyen" : null, rejected ? java.sql.Timestamp.from(Instant.now()) : null,
                    orderId);
        });
        return id;
    }

    /** Hikari runs without auto-commit: a write outside a transaction would be rolled back. */
    private void sql(String statement, Object... values) {
        tx.executeWithoutResult(s -> jdbc.update(statement, values));
    }
}
