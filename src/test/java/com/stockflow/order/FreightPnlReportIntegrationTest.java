package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.internal.service.OrderFreightMarginService;
import com.stockflow.order.internal.service.QuoteShippingBudgetService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.QuoteProjects;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The freight P&L over HTTP with security on (owner decision 2026-12-04): a quote estimated by vehicles (priced at the
 * demo vehicle types' rental, no API carrier in tests), surcharged, sent, accepted, converted and its contract signed
 * today; the report of this month for the customer has that order, its row the order's own freight margin, and totals
 * that add up. Only {@code reporting-freight-pnl:READ} reads it and the order's figure: Sales are refused both.
 */
@SecuredIntegrationTest
@org.springframework.test.context.TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class FreightPnlReportIntegrationTest {

    private static final String REPORT = "/api/v1/reports/freight-pnl";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired Quotes quotes;
    @Autowired QuoteShippingBudgetService budgets;
    @Autowired CustomerService customers;
    @Autowired OrderFreightMarginService freightMargins;

    private SecuredMvc http;
    private UUID manager;
    private UUID accountant;
    private UUID salesStaff;
    private UUID customerId;
    private UUID orderId;
    private OrderFreightMarginService.Margin expected;

    @BeforeEach
    void aSignedOrderWithItsSentBudget() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        manager = staff.staff("SALES_MANAGER");
        accountant = staff.staff("ACCOUNTANT");
        salesStaff = staff.staff("SALES_STAFF");

        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        CurrentUser sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        CurrentUser portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Freight PnL', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "freight-pnl-" + customerId + "@example.com"));
        UUID addressId = customers.addAddress(customerId, salesUser, true, new SaveAddressCommand("SHIPPING",
                "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734", "Phuong Ben Nghe", "79",
                "Thanh pho Ho Chi Minh", "VN", null, false, null)).addressId();
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));

        Quotes.QuoteView drafted = quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(issued.sku(),
                        20, List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null,
                        new BigDecimal("5000"))), null, List.of(), 2, null, null, addressId,
                        DemoData.WAREHOUSE_HCM)));
        budgets.estimate(sales, new QuoteShippingBudgetService.Request(drafted.id(), null,
                drafted.originWarehouseId(), drafted.deliveryAddressId(), null, drafted.plannedDeliveryBatches(),
                drafted.lines().stream().map(l -> new QuoteShippingBudgetService.RequestLine(l.sku(), l.cartons(),
                        l.batchCartons())).toList()));
        Quotes.QuoteView sent = quotes.send(sales, drafted.id(), quotes.get(sales, drafted.id()).version());
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(),
                Map.of(seen.lines().getFirst().id(), 20)));
        Quotes.QuoteView accepted = quotes.get(sales, sent.id());
        orderId = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), addressId, null))
                .convertedOrder().orderId();
        new ConfirmedOrders(context).sign(orderId, ConfirmedOrders.paidOnSigning(), 2);
        expected = freightMargins.margin(sales, orderId);
    }

    @Test
    @DisplayName("the month's report for the customer: one row, the order's own freight margin with its customer and "
            + "the day its contract was signed; totals over the filter")
    void theMonthsReport() throws Exception {
        assertThat(expected.budgetStatus()).isEqualTo("PRICED");
        assertThat(expected.vehicleBudget()).isNotNull();
        String month = YearMonth.now(ConfirmedOrders.VIETNAM).toString();

        JsonNode report = data(http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", month)
                .param("to", month).param("customerId", customerId.toString())).andExpect(status().isOk()));

        assertThat(report.at("/from").asText()).isEqualTo(month);
        assertThat(report.at("/to").asText()).isEqualTo(month);
        assertThat(report.at("/rows/totalElements").asLong()).isEqualTo(1);
        JsonNode row = report.at("/rows/items/0");
        assertThat(row.at("/orderId").asText()).isEqualTo(orderId.toString());
        assertThat(row.at("/orderNumber").asText()).isEqualTo(expected.orderNumber());
        assertThat(row.at("/quoteId").asText()).isEqualTo(expected.quoteId().toString());
        assertThat(row.at("/budgetStatus").asText()).isEqualTo("PRICED");
        assertThat(row.at("/shippingFeeCharged").decimalValue()).isEqualByComparingTo("100000");
        assertThat(row.at("/vehicleCost").decimalValue()).isEqualByComparingTo(expected.vehicleCost());
        assertThat(row.at("/vehicleBudget").decimalValue()).isEqualByComparingTo(expected.vehicleBudget());
        assertThat(row.at("/margin").decimalValue()).isEqualByComparingTo(expected.margin());
        assertThat(row.at("/batches").size()).isEqualTo(expected.batches().size());
        assertThat(row.at("/customerId").asText()).isEqualTo(customerId.toString());
        assertThat(row.at("/customerName").asText()).isEqualTo("Cong ty Freight PnL");
        assertThat(row.at("/customerCode").asText()).isNotBlank();
        assertThat(row.at("/contractSignedOn").asText()).isEqualTo(LocalDate.now(ConfirmedOrders.VIETNAM).toString());

        JsonNode totals = report.at("/totals");
        assertThat(totals.at("/orders").asLong()).isEqualTo(1);
        assertThat(totals.at("/shippingFeeCharged").decimalValue()).isEqualByComparingTo("100000");
        assertThat(totals.at("/vehicleCost").decimalValue()).isEqualByComparingTo(expected.vehicleCost());
        assertThat(totals.at("/vehicleBudget").decimalValue()).isEqualByComparingTo(expected.vehicleBudget());
        assertThat(totals.at("/margin").decimalValue()).isEqualByComparingTo(expected.margin());
        assertThat(totals.at("/marginPercent").decimalValue()).isEqualByComparingTo(expected.marginPercent());

        // The accountant reads it too; a month before the signing has nothing of this customer's.
        http.asRole(Role.ACCOUNTANT, accountant, get(REPORT).param("from", month).param("to", month)
                .param("customerId", customerId.toString()).param("sort", "orderNumber,desc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows.totalElements").value(1));
        String before = YearMonth.now(ConfirmedOrders.VIETNAM).minusMonths(1).toString();
        JsonNode empty = data(http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", before)
                .param("to", before).param("customerId", customerId.toString())).andExpect(status().isOk()));
        assertThat(empty.at("/totals/orders").asLong()).isZero();
        assertThat(empty.at("/totals/vehicleBudget").isNull() || empty.at("/totals/vehicleBudget").isMissingNode())
                .as("no priced order, no budget").isTrue();
        assertThat(empty.at("/rows/items").size()).isZero();
    }

    @Test
    @DisplayName("reporting-freight-pnl:READ only: Sales are refused the report and the order's freight margin; the "
            + "Sales Manager and the accountant read the order's figure")
    void onlyTheFreightPnlGrantReads() throws Exception {
        String month = YearMonth.now(ConfirmedOrders.VIETNAM).toString();
        http.asRole(Role.SALES_STAFF, salesStaff, get(REPORT).param("from", month).param("to", month))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_STAFF, salesStaff, get("/api/v1/orders/" + orderId + "/freight-margin"))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_MANAGER, manager, get("/api/v1/orders/" + orderId + "/freight-margin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.orderId").value(orderId.toString()));
        http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/orders/" + orderId + "/freight-margin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shippingFeeCharged").value(100000));
    }

    @Test
    @DisplayName("the period: at most 12 months, not ending before it starts, written YYYY-MM; an unknown customer is "
            + "404; a sort outside the list is 400")
    void thePeriodIsChecked() throws Exception {
        YearMonth now = YearMonth.now(ConfirmedOrders.VIETNAM);
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", now.minusMonths(11).toString())
                .param("to", now.toString())).andExpect(status().isOk());
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", now.minusMonths(12).toString())
                .param("to", now.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("to"));
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", now.toString())
                .param("to", now.minusMonths(1).toString())).andExpect(status().isBadRequest());
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", "2026-13").param("to", now.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("from"));
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", now.toString()).param("to", now.toString())
                .param("customerId", UUID.randomUUID().toString())).andExpect(status().isNotFound());
        http.asRole(Role.SALES_MANAGER, manager, get(REPORT).param("from", now.toString()).param("to", now.toString())
                .param("sort", "customerName,asc")).andExpect(status().isBadRequest());
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }
}
