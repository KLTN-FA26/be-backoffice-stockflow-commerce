package com.stockflow.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.ActiveSessionCheck;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.security.SessionValidator;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.LoginCommand;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Pricing with security ON on real PostgreSQL, since B2.4 (owner decision 15/12/2026; ADR-0021): there is no price per
 * customer and none per customer group - the customer-prices screen, its routes and its permission are gone - and a
 * quote is measured against the SKU's floor, worked out from its cost and the margin bands. Sales negotiate, a price
 * below the floor waits for the Sales Manager, and only the customer accepts.
 *
 * <p>Since 5-3 (13 BR-04, D14) the storefront shows no price and there is no group price; since 5-2 a customer cannot
 * check out at all.</p>
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class, CustomerPricingIntegrationTest.LocalKeys.class})
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CustomerPricingIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalKeys {
        @Bean
        @Primary
        JwtDecoder localTestDecoder(RSAKey key, ActiveSessionCheck sessions) throws Exception {
            var decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    JwtValidators.createDefault(), new SessionValidator(sessions)));
            return decoder;
        }
    }

    /** A published stock variant: checkout. Not a SKU a customer's own price is set for. */
    private static final String BLANK = ConfirmedDesigns.BLANK;
    /** A price of the customer's own on {@link #BLANK}, kept from before 4B-2. */
    private static final long KEPT = 12_500_000;
    private static final String PASSWORD = "Pricing428Pass";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired IdentityService identities;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TransactionTemplate tx;
    @Autowired CustomerService customers;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    @Autowired EntityManager entityManager;

    private String admin;
    private String sales;
    private String warehouse;
    private UUID salesId;

    @BeforeAll
    void staff() {
        admin = token(account("SALES_MANAGER"));
        UUID salesUser = account("SALES_STAFF");
        sales = token(salesUser);
        salesId = salesUser;
        warehouse = token(account("WAREHOUSE_STAFF"));
    }

    /** B2.4: the customer's own price list is gone - its routes, whoever asks, its permission and its tables. */
    @Test
    void theCustomerPriceListIsGone() throws Exception {
        Buyer own = buyer("ACTIVE");
        String sku = ownSku(own);
        String path = "/api/v1/catalog/customer-prices/" + own.customerId() + "/" + sku;
        for (String token : List.of(admin, sales, own.token())) {
            mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json")
                    .content("{\"tiers\":[{\"minQuantity\":1,\"unitPrice\":11000}]}"))
                    .andExpect(status().isNotFound());
            mvc.perform(get(path).header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
            mvc.perform(get("/api/v1/catalog/customer-prices").param("customerId", own.customerId().toString())
                    .header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
        }
        // The portal's price endpoint went with 5-3, whoever asks.
        for (String asked : List.of(sku, BLANK)) {
            mvc.perform(get("/api/v1/catalog/products/prices").param("sku", asked)
                    .header("Authorization", "Bearer " + own.token())).andExpect(status().isNotFound());
        }
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM identity.permission WHERE resource = 'catalog-customer-prices'", Long.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT to_regclass('catalog.customer_price') IS NULL", Boolean.class)).isTrue();
    }

    /** 13 BR-04, D14: no group price - a customer's group prices nothing, and its routes are gone. */
    @Test
    void aGroupHasNoPrice() throws Exception {
        UUID segment = Identifiers.newId();
        Buyer grouped = buyer("ACTIVE");
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO customer.segment(id, code, name, version, created_at) VALUES (?, ?, 'Dai ly', 0, now())",
                    segment, ("SEG-" + segment).toUpperCase());
            jdbc.update("UPDATE customer.customer SET segment_id=? WHERE id=?", segment, grouped.customerId());
        });
        String path = "/api/v1/catalog/segment-prices/" + segment + "/" + BLANK;
        mvc.perform(post(path).header("Authorization", "Bearer " + admin).contentType("application/json")
                .content("{\"price\":11000000}")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/catalog/segment-prices").param("segmentId", segment.toString())
                .header("Authorization", "Bearer " + admin)).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity.permission WHERE resource = 'catalog-segment-prices'",
                Long.class)).isZero();

        // Nor is a grouped customer charged anything at checkout: there is no checkout for a customer (team plan 5-2).
        order(grouped, List.of(line(BLANK, 1, KEPT))).andExpect(status().isForbidden());
    }

    @Test
    void aCustomerCannotCheckOutAtAll() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);

        // The customer does not place orders (kltn-docs 14 BR-01, BR-02; team plan 5-2): its own SKU is quoted, a stock
        // variant is drawn up by Sales, and the checkout that priced them is gone, at any price.
        order(buyer, List.of(line(sku, 10, 9_000L))).andExpect(status().isForbidden());
        order(buyer, List.of(line(BLANK, 1, 9_000L))).andExpect(status().isForbidden());
    }

    /**
     * B2.3 (BR-Q11, replacing 14 BR-10's "10% below the customer's own price"): Sales negotiate any valid price, but one
     * below the SKU's floor waits for the Sales Manager, who alone approves it - over HTTP, with security on.
     * Server-side validation, the quote's price snapshot, audit and the customer's own acceptance all stay; the quote
     * keeps its price when the SKU's cost changes. Where a quote line's price starts from, and a SKU with no cost, are
     * QuotePriceApprovalIntegrationTest's.
     */
    @Test
    void aNegotiatedPriceFarBelowWaitsForTheSalesManagerAndOnlyTheCustomerAccepts() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        // The quote's pricing request is costed at 750 a piece below (floor 825 a piece).
        CurrentUser salesUser = salesUser();

        // Invalid prices are refused on the server, whoever negotiated them.
        for (String invalid : List.of("0", "10.5", "-5")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> drawnQuotes.create(salesUser, buyer.customerId(), quote(buyer, sku, invalid)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).as(invalid).isIn(ErrorCode.VALIDATION_FAILED,
                                    // 10.5 a piece: a carton price that gives no whole price a piece.
                                    ErrorCode.QUOTE_CARTON_PRICE_NOT_DIVISIBLE));
        }

        // Below the floor: Sales sends it, and it waits for the Sales Manager - still a draft.
        // What a send needs of its shipping (VC-2, VC-7, VC-9, VC-14): an address, a warehouse, surcharges, a budget.
        Quotes.QuoteView created = sendable().prepare(salesUser, drawnQuotes.create(salesUser, buyer.customerId(), quote(buyer, sku, "800"),
                java.util.Map.of(sku, 750L)));
        assertThat(created.lines().getFirst().tiers()).extracting(t -> t.unitPrice().longValue()).containsExactly(800L);
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/sending").header("Authorization", "Bearer " + warehouse)
                        .contentType("application/json").content("{\"version\":" + created.version() + "}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/sending").header("Authorization", "Bearer " + sales)
                        .contentType("application/json").content("{\"version\":" + created.version() + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.priceReviewPending").value(true));
        mvc.perform(get("/api/v1/quotes/" + created.id()).header("Authorization", "Bearer " + buyer.token()))
                .andExpect(status().isNotFound());
        long waiting = quotes.get(salesUser, created.id()).version();
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/price-approval").header("Authorization", "Bearer " + sales)
                        .contentType("application/json").content("{\"version\":" + waiting + "}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/price-approval").header("Authorization", "Bearer " + admin)
                        .contentType("application/json").content("{\"version\":" + waiting
                                + ",\"note\":\"Khach lon\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.priceReview.outcome").value("APPROVED"));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM platform.audit_log WHERE resource_type='quote' AND resource_id=? AND outcome='SUCCESS'""",
                Long.class, created.id().toString())).isGreaterThanOrEqualTo(1);

        // Acceptance is still the customer's: not Sales, not another customer.
        long version = quotes.get(salesUser, created.id()).version();
        String acceptance = "{\"version\":" + version + "}";
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/acceptance").header("Authorization", "Bearer " + sales)
                .contentType("application/json").content(acceptance)).andExpect(status().isForbidden());
        Buyer other = buyer("ACTIVE");
        mvc.perform(get("/api/v1/quotes/" + created.id()).header("Authorization", "Bearer " + other.token()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/acceptance").header("Authorization", "Bearer " + other.token())
                .contentType("application/json").content(acceptance)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/quotes/" + created.id()).header("Authorization", "Bearer " + buyer.token()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.lines[0].measure").value("CARTON"))
                .andExpect(jsonPath("$.data.lines[0].unitsPerCarton").value(10))
                .andExpect(jsonPath("$.data.lines[0].tiers[0].unitPrice").value(800));

        // The quote keeps its negotiated price when the SKU's cost changes (14 BR-06): a new sheet above the price.
        com.stockflow.support.CostSheetRows.requestSheet(jdbc, tx, entityManager, sku, 2_000);
        assertThat(quotes.get(salesUser, created.id()).lines().getFirst().tiers())
                .extracting(t -> t.unitPrice().longValue()).containsExactly(800L);
    }

    private Quotes.Draft quote(Buyer buyer, String sku, String unitPrice) {
        return (
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(sku, 1, List.of(new Quotes.Tier(1, new BigDecimal(unitPrice)))))));
    }

    // ---------------------------------------------------------------- fixtures

    private record Buyer(UUID customerId, String token) {
    }

    private CurrentUser salesUser() {
        return new CurrentUser(salesId, "sales", Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL, Set.of(), Set.of());
    }

    /** One of the buyer's own SKUs, sold in cartons of 10 (4B-2). */
    private String ownSku(Buyer buyer) {
        return CustomerSkuRows.issue(jdbc, tx, entityManager, buyer.customerId(), 10).sku();
    }

    /** A customer with a portal account (password set), a default shipping address and this status. */
    private Buyer buyer(String status) {
        UUID user = Identifiers.newId();
        UUID customer = Identifiers.newId();
        String email = "buyer-" + user + "@example.test";
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.app_user(id, username, email, password_hash, full_name, status, version, created_at)
                    VALUES (?, ?, ?, ?, 'Buyer', 'ACTIVE', 0, now())""", user, email, email, passwordEncoder.encode(PASSWORD));
            jdbc.update("""
                    INSERT INTO identity.user_role(id, user_id, role_id, version, created_at)
                    SELECT ?, ?, id, 0, now() FROM identity.app_role WHERE code = 'CUSTOMER'""", Identifiers.newId(), user);
            jdbc.update("""
                    INSERT INTO customer.customer(id, user_id, full_name, email, phone, status, version, created_at)
                    VALUES (?, ?, 'Cong ty Mua Ly', ?, '0901234567', ?, 0, now())""", customer, user, email, status);
        });
        customers.addAddress(customer, null, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A", "0901234567",
                "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
        return new Buyer(customer, identities.login(new LoginCommand(email, PASSWORD, null, "scrum428")).accessToken());
    }

    private UUID account(String role) {
        UUID id = Identifiers.newId();
        String name = "staff-" + role.toLowerCase() + "-" + id;
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.app_user(id, username, email, password_hash, full_name, status, version, created_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', 0, now())""",
                    id, name, name + "@example.test", passwordEncoder.encode(PASSWORD), role);
            jdbc.update("""
                    INSERT INTO identity.user_role(id, user_id, role_id, version, created_at)
                    SELECT ?, ?, id, 0, now() FROM identity.app_role WHERE code = ?""", Identifiers.newId(), id, role);
        });
        return id;
    }

    private String token(UUID userId) {
        String username = jdbc.queryForObject("SELECT username FROM identity.app_user WHERE id=?", String.class, userId);
        return identities.login(new LoginCommand(username, PASSWORD, null, "scrum428")).accessToken();
    }

    private ResultActions order(Buyer buyer, List<Map<String, Object>> lines) throws Exception {
        return mvc.perform(post("/api/v1/orders").header("Authorization", "Bearer " + buyer.token())
                .contentType("application/json").content(mapper.writeValueAsString(Map.of(
                        "requestId", UUID.randomUUID(), "customerId", buyer.customerId(), "lines", lines))));
    }

    private static Map<String, Object> line(String sku, int quantity, long unitPrice) {
        return Map.of("sku", sku, "quantity", quantity, "unitPrice", unitPrice);
    }

    /**
     * What a send needs since the shipping fee plan of 2026-12-01 - the delivery address, the origin warehouse, the
     * surcharges and a matching budget estimate (VC-2, VC-7, VC-9, VC-14) - made before each send here.
     */
    private com.stockflow.support.SendableQuotes sendable() {
        return new com.stockflow.support.SendableQuotes(quotes);
    }
}
