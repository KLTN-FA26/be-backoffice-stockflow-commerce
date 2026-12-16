package com.stockflow.reporting;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B3.3 over HTTP with security on: who may read the margin report (LUONG-NGHIEP-VU 6: the Sales Manager and the
 * Accountant, never Sales staff), the shape of a page, and that a page reads a fixed number of statements whatever it
 * holds. The quotes are made through the real flow ({@link MarginQuotes}): SKU B (12 a carton, cost 500, CUP_KRAFT,
 * 20 % / 50 %), Q1 and Q2 of 2 cartons at 1 000 sent at once, Q3 of 4 cartons at 450 approved below cost.
 */
@SecuredIntegrationTest
class MarginReportHttpIntegrationTest {

    private static final String BASE = "/api/v1/reports/margins";
    private static final List<String> READS = List.of(BASE + "/quotes", BASE + "/orders", BASE + "/summary",
            BASE + "/quotes/export", BASE + "/orders/export");

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    private SecuredMvc mvc;
    private MarginQuotes world;
    private MarginQuotes.Customer customer;

    @BeforeEach
    void setUp() {
        mvc = new SecuredMvc(mockMvc, decoder);
        world = new MarginQuotes(context);
        customer = world.customer(world.staff(Role.SALES_STAFF), "Cong ty Bien Http");
        CustomerSkuRows.Issued b = world.sku(customer, 12, new long[][] {{1, 500}});
        world.typed(b, "CUP_KRAFT");
        world.sent(customer, MarginQuotes.line(b.sku(), 2, new long[][] {{1, 1000}}));
        world.sent(customer, MarginQuotes.line(b.sku(), 2, new long[][] {{1, 1000}}));
        world.approved(customer, "Thanh ly", MarginQuotes.line(b.sku(), 4, new long[][] {{1, 450}}));
    }

    private UUID user() {
        return tx.execute(s -> ReferenceRows.user(entityManager));
    }

    @Test
    @DisplayName("Sales staff and customers are refused every read; the Sales Manager and the Accountant read it all")
    void whoReads() throws Exception {
        for (String path : READS) {
            mvc.asRole(Role.SALES_STAFF, user(), get(path)).andExpect(status().isForbidden());
            mvc.asCustomer(user(), get(path)).andExpect(status().isForbidden());
            mvc.asRole(Role.WAREHOUSE_MANAGER, user(), get(path)).andExpect(status().isForbidden());
        }
        String query = "?salesUserId=" + customer.sales().userId();
        for (Role role : List.of(Role.SALES_MANAGER, Role.ACCOUNTANT)) {
            for (String path : READS) {
                mvc.asRole(role, user(), get(path + query)).andExpect(status().isOk());
            }
        }
    }

    @Test
    @DisplayName("A page: rows with their lines, breaks, totals, names and approvals; the summary in the same figures")
    void shape() throws Exception {
        JsonNode data = json.readTree(mvc.asRole(Role.ACCOUNTANT, user(), get(BASE + "/quotes?size=2&salesUserId="
                + customer.sales().userId())).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).path("data");

        assertThat(data.path("basis").asText()).isEqualTo("QUOTES");
        assertThat(data.path("rows").path("totalElements").asLong()).isEqualTo(3);
        JsonNode first = data.path("rows").path("items").get(0);
        assertThat(first.path("customerName").asText()).isEqualTo("Cong ty Bien Http");
        assertThat(first.path("salesName").isNull()).isFalse();
        assertThat(first.path("belowCost").asBoolean()).isTrue();
        // 450 x 48 = 21 600; 500 x 48 = 24 000; -2 400 / 24 000 = -10.00 % on cost.
        assertThat(first.path("totals").path("revenue").decimalValue()).isEqualByComparingTo("21600");
        assertThat(first.path("totals").path("marginAmount").decimalValue()).isEqualByComparingTo("-2400");
        assertThat(first.path("kind").asText()).isEqualTo("STANDARD");
        assertThat(first.path("totals").path("marginOnCostPercent").decimalValue()).isEqualByComparingTo("-10.00");
        assertThat(first.path("totals").has("marginPercent")).as("the base is in the name").isFalse();
        JsonNode tier = first.path("lines").get(0).path("tiers").get(0);
        assertThat(tier.path("zone").asText()).isEqualTo("BELOW_COST");
        assertThat(tier.path("marginOnCostPercent").decimalValue()).isEqualByComparingTo("-10.00");
        assertThat(first.path("lines").get(0).path("reversal").asBoolean()).isFalse();
        assertThat(first.path("lines").get(0).path("marginOnCostPercent").decimalValue())
                .isEqualByComparingTo("-10.00");
        assertThat(tier.path("approval").path("approvedBy").asText()).isEqualTo(world.manager.userId().toString());
        assertThat(tier.path("approval").path("reason").asText()).isEqualTo("Thanh ly");
        assertThat(first.path("lines").get(0).path("productTypeName").asText()).isNotBlank();
        assertThat(first.path("reviews").get(0).path("outcome").asText()).isEqualTo("APPROVED");

        JsonNode summary = json.readTree(mvc.asRole(Role.SALES_MANAGER, user(), get(BASE + "/summary?salesUserId="
                + customer.sales().userId())).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).path("data");
        // 24 000 + 24 000 + 21 600 = 69 600; 12 000 + 12 000 + 24 000 = 48 000; 21 600 / 48 000 = 45.00 %.
        assertThat(summary.path("total").path("revenue").decimalValue()).isEqualByComparingTo("69600");
        assertThat(summary.path("total").path("cost").decimalValue()).isEqualByComparingTo("48000");
        assertThat(summary.path("total").path("marginOnCostPercent").decimalValue()).isEqualByComparingTo("45.00");
        assertThat(summary.path("bySales").get(0).path("salesUserId").asText())
                .isEqualTo(customer.sales().userId().toString());
        assertThat(summary.path("byProductType").get(0).path("productTypeName").asText()).isNotBlank();
        assertThat(summary.path("plateCostBorneByCompany").isNull()
                || summary.path("plateCostBorneByCompany").isMissingNode()).as("quotes basis: no plate cost").isTrue();

        mvc.asRole(Role.SALES_MANAGER, user(), get(BASE + "/quotes?from=2026-01-01&to=2027-12-31"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("A page of one row and a page of three read the same number of statements")
    void aFixedStatementCount() throws Exception {
        String token = mvc.token(Role.SALES_MANAGER, user());
        String one = BASE + "/quotes?size=1&salesUserId=" + customer.sales().userId();
        String three = BASE + "/quotes?size=3&salesUserId=" + customer.sales().userId();
        mockMvc.perform(get(one).header("Authorization", token)).andExpect(status().isOk());
        mockMvc.perform(get(three).header("Authorization", token)).andExpect(status().isOk());

        long forOne = statements(() -> mockMvc.perform(get(one).header("Authorization", token))
                .andExpect(status().isOk()));
        long forThree = statements(() -> mockMvc.perform(get(three).header("Authorization", token))
                .andExpect(status().isOk()));
        long summary = statements(() -> mockMvc.perform(get(BASE + "/summary?salesUserId="
                + customer.sales().userId()).header("Authorization", token)).andExpect(status().isOk()));

        // Measured 16/12/2026: 7 for a page of one row and of three (the request's own included), 5 for the summary.
        assertThat(forThree).as("statements: one row %d, three rows %d", forOne, forThree).isEqualTo(forOne);
        assertThat(forOne).as("a small fixed number").isLessThanOrEqualTo(10);
        assertThat(summary).as("the summary").isLessThanOrEqualTo(10);
    }

    /** The SQL statements Hibernate and JdbcTemplate run on this thread during {@code call}. */
    private static long statements(ThrowingRunnable call) throws Exception {
        String thread = Thread.currentThread().getName();
        List<Logger> loggers = new ArrayList<>();
        List<Level> levels = new ArrayList<>();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        for (String name : List.of("org.hibernate.SQL", "org.springframework.jdbc.core.JdbcTemplate")) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            loggers.add(logger);
            levels.add(logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(appender);
        }
        try {
            call.run();
        } finally {
            for (int i = 0; i < loggers.size(); i++) {
                loggers.get(i).detachAppender(appender);
                loggers.get(i).setLevel(levels.get(i));
            }
        }
        return appender.list.stream().filter(e -> thread.equals(e.getThreadName()))
                .filter(e -> e.getLoggerName().equals("org.hibernate.SQL")
                        || e.getFormattedMessage().startsWith("Executing")).count();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
