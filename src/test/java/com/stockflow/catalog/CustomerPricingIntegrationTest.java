package com.stockflow.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.stockflow.catalog.internal.service.CustomerPriceService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SCRUM-428 end to end with security ON on real PostgreSQL, since 4B-2 (kltn-docs 13 BR-02, BR-05, BR-06, BR-10): a
 * customer's own price is set for one of its own SKUs, by tiers of cartons and a price per piece, by the Sales Manager;
 * Sales reads it and a quote starts from it; the customer never sees it, and checkout never charges it.
 *
 * <p>Since 5-3 (13 BR-04, D14) the storefront shows no price and there is no group price; since 2026-11-26 a quote
 * starts from the customer's own price, else the variant's standard price, and one priced too far below waits for the
 * Sales Manager (14 BR-10). Checkout - until 5-2 removes it - charges a stock variant (the demo cup's published blank LY-GIAY-DEMO-12OZ)
 * only a price of the customer's own kept from before 4B-2.</p>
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
    @Autowired CustomerPriceService prices;
    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;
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

    @Test
    void aCustomersPricesAreListedChangedLastFirst() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String older = ownSku(buyer);
        String newer = ownSku(buyer);
        createPrice(buyer.customerId(), older, tiers(Map.of(1, 11_000L))).andExpect(status().isCreated());
        createPrice(buyer.customerId(), newer, tiers(Map.of(1, 12_000L))).andExpect(status().isCreated());
        String list = "/api/v1/catalog/customer-prices";
        String firstRead = mvc.perform(get(list).param("customerId", buyer.customerId().toString())
                        .header("Authorization", "Bearer " + sales))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(mapper.readTree(firstRead).findValuesAsText("sku"))
                .as(jdbc.queryForList("select sku, created_at, last_modified_at from catalog.customer_price"
                        + " where customer_id = ?", buyer.customerId()).toString())
                .containsExactly(newer, older);
        // Changing the older one's tiers puts it first (a list is read as "what changed last", SORT-COL-0303), not by SKU.
        mvc.perform(put(path(buyer.customerId(), older)).header("Authorization", "Bearer " + admin)
                        .contentType("application/json").content(withVersion(tiers(Map.of(1, 9_000L)), 0)))
                .andExpect(status().isOk());
        mvc.perform(get(list).param("customerId", buyer.customerId().toString())
                        .header("Authorization", "Bearer " + sales))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].sku").value(older))
                .andExpect(jsonPath("$.data[1].sku").value(newer));
    }

    @Test
    void onlyTheSalesManagerSetsAPriceOnTheCustomersOwnSkuAndInputIsChecked() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        String tiers = tiers(Map.of(1, 11_000L, 2, 10_000L));
        mvc.perform(post(path(buyer.customerId(), sku)).contentType("application/json").content(tiers))
                .andExpect(status().isUnauthorized());
        for (String caller : List.of(sales, warehouse, buyer.token())) {
            mvc.perform(post(path(buyer.customerId(), sku)).header("Authorization", "Bearer " + caller)
                    .contentType("application/json").content(tiers)).andExpect(status().isForbidden());
        }
        mvc.perform(get(path(buyer.customerId(), sku)).header("Authorization", "Bearer " + warehouse))
                .andExpect(status().isForbidden());
        // 13 BR-10: never the customer's to read.
        mvc.perform(get(path(buyer.customerId(), sku)).header("Authorization", "Bearer " + buyer.token()))
                .andExpect(status().isForbidden());

        createPrice(buyer.customerId(), sku, tiers).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.measure").value("CARTON"))
                .andExpect(jsonPath("$.data.moq").value(1)).andExpect(jsonPath("$.data.version").value(0));
        mvc.perform(get(path(buyer.customerId(), sku)).header("Authorization", "Bearer " + sales))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.tiers[1].unitPrice").value(10_000))
                .andExpect(jsonPath("$.data.customerName").value("Cong ty Mua Ly"))
                .andExpect(jsonPath("$.data.customerCode").isNotEmpty());
        // The list carries whose prices they are, so the screen needs no customer lookup.
        mvc.perform(get("/api/v1/catalog/customer-prices").param("customerId", buyer.customerId().toString())
                        .header("Authorization", "Bearer " + sales))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].sku").value(sku))
                .andExpect(jsonPath("$.data[0].customerName").value("Cong ty Mua Ly"))
                .andExpect(jsonPath("$.data[0].customerCode").isNotEmpty());
        createPrice(buyer.customerId(), sku, tiers).andExpect(status().isConflict());

        for (String invalid : List.of(
                "{\"tiers\":[]}",
                "{\"tiers\":[{\"minQuantity\":2,\"unitPrice\":5},{\"minQuantity\":2,\"unitPrice\":4}]}",
                "{\"tiers\":[{\"minQuantity\":1,\"unitPrice\":10.5}]}",
                "{\"tiers\":[{\"minQuantity\":1,\"unitPrice\":0}]}",
                "{\"tiers\":[{\"minQuantity\":0,\"unitPrice\":10}]}")) {
            Buyer fresh = buyer("ACTIVE");
            createPrice(fresh.customerId(), ownSku(fresh), invalid).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/catalog/customer-prices/" + buyer.customerId() + "/NO-SUCH-SKU")
                        .header("Authorization", "Bearer " + admin).contentType("application/json").content(tiers))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("VARIANT_NOT_FOUND"));
        mvc.perform(post(path(UUID.randomUUID(), sku)).header("Authorization", "Bearer " + admin)
                        .contentType("application/json").content(tiers))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        // Not on a stock variant (13 BR-05: the customer's own SKUs), and another customer's SKU is not there at all.
        createPrice(buyer.customerId(), BLANK, tiers).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_REQUIRED"));
        Buyer other = buyer("ACTIVE");
        createPrice(other.customerId(), sku, tiers).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("VARIANT_NOT_FOUND"));

        mvc.perform(put(path(buyer.customerId(), sku)).header("Authorization", "Bearer " + admin)
                        .contentType("application/json").content(withVersion(tiers(Map.of(1, 9_000L)), 7)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM platform.audit_log WHERE resource_type='customer-price' AND resource_id=?
                  AND action='CREATE' AND outcome='SUCCESS'""", Long.class, buyer.customerId().toString())).isEqualTo(1);
    }

    /**
     * 13 BR-04, BR-10: the portal's price route and Sales' "what the customer pays now" are gone; the internal price is
     * read as it is. Every storefront screen is {@code StorefrontWithoutPricesIntegrationTest}'s.
     */
    @Test
    void thePortalPriceRouteAndTheSalesScheduleAreGone() throws Exception {
        Buyer own = buyer("ACTIVE");
        String sku = ownSku(own);
        createPrice(own.customerId(), sku, tiers(Map.of(2, 11_000L, 10, 10_000L))).andExpect(status().isCreated());

        // The portal's price endpoint is gone, whoever asks.
        for (String asked : List.of(sku, BLANK)) {
            mvc.perform(get("/api/v1/catalog/products/prices").param("sku", asked)
                    .header("Authorization", "Bearer " + own.token())).andExpect(status().isNotFound());
        }
        // Sales' "what the customer pays now" was the storefront's resolution: gone with it; the price is read as it is.
        mvc.perform(get(path(own.customerId(), sku) + "/schedule").header("Authorization", "Bearer " + sales))
                .andExpect(status().isNotFound());
        mvc.perform(get(path(own.customerId(), sku)).header("Authorization", "Bearer " + sales))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.moq").value(2));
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
        createPrice(buyer.customerId(), sku, tiers(Map.of(1, 9_000L))).andExpect(status().isCreated());

        // The customer does not place orders (kltn-docs 14 BR-01, BR-02; team plan 5-2): its own SKU is quoted, a stock
        // variant is drawn up by Sales, and the checkout that priced them is gone, at any price.
        order(buyer, List.of(line(sku, 10, 9_000L))).andExpect(status().isForbidden());
        order(buyer, List.of(line(BLANK, 1, 9_000L))).andExpect(status().isForbidden());
    }

    @Test
    void concurrentEditorsAreSerialised() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        List<Object> creates = race(List.of(
                () -> prices.create(buyer.customerId(), sku, List.of(tier(1, 11_000L)), null),
                () -> prices.create(buyer.customerId(), sku, List.of(tier(1, 10_000L)), null)));
        assertThat(creates.stream().filter(CustomerPriceService.PriceView.class::isInstance)).hasSize(1);
        assertThat(creates.stream().filter(BusinessException.class::isInstance)
                .map(e -> ((BusinessException) e).errorCode())).containsExactly(ErrorCode.CONFLICT);

        List<Object> edits = race(List.of(
                () -> prices.replace(buyer.customerId(), sku, List.of(tier(1, 9_000L)), null, 0),
                () -> prices.replace(buyer.customerId(), sku, List.of(tier(1, 8_000L)), null, 0)));
        assertThat(edits.stream().filter(CustomerPriceService.PriceView.class::isInstance)).hasSize(1);
        assertThat(edits.stream().filter(BusinessException.class::isInstance)
                .map(e -> ((BusinessException) e).errorCode())).containsExactly(ErrorCode.OPTIMISTIC_LOCK);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM catalog.customer_price_tier t JOIN catalog.customer_price p ON p.id = t.customer_price_id
                WHERE p.customer_id = ?""", Long.class, buyer.customerId())).isEqualTo(1);
    }

    @Test
    void aQuoteStartsFromTheCustomersPriceAndKeepsIt() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        createPrice(buyer.customerId(), sku, tiers(Map.of(2, 11_000L, 5, 10_000L))).andExpect(status().isCreated());

        CurrentUser salesUser = salesUser();
        Quotes.QuoteView quote = quotes.create(salesUser, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), buyer.customerId(),
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(sku, 5, null)))));
        assertThat(quote.lines().getFirst().moq()).as("2 cartons").isEqualTo(2);
        assertThat(quote.lines().getFirst().tiers()).extracting(t -> t.minQuantity()).containsExactly(2, 5);
        assertThat(quote.lines().getFirst().proposedUnitPrice()).isEqualByComparingTo("10000");

        prices.replace(buyer.customerId(), sku, List.of(tier(1, 5_000L)), null, 0);
        Quotes.QuoteView reread = quotes.get(salesUser, quote.id());
        assertThat(reread.lines().getFirst().tiers()).extracting(t -> t.unitPrice().longValue())
                .containsExactly(11_000L, 10_000L);

        // Tiers Sales types in win over the customer's price.
        Quotes.QuoteView typed = quotes.create(salesUser, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), buyer.customerId(),
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(1, new BigDecimal("12000"))))))));
        assertThat(typed.lines().getFirst().tiers()).extracting(t -> t.unitPrice().longValue()).containsExactly(12_000L);
    }

    @Test
    void aQuoteLineWithoutTiersForASkuWithNeitherAPriceOfTheCustomersOwnNorAStandardPriceAsksSalesToEnterThem()
            throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        com.stockflow.support.CustomerSkuRows.withoutStandardPrice(jdbc, tx, sku);
        Quotes.Create create = com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), buyer.customerId(),
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(sku, 5, null))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> quotes.create(salesUser(), create))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.errorCode().httpStatus()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("enter the line's price tiers");
                });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE customer_id=?", Long.class,
                buyer.customerId())).isZero();
    }

    /**
     * kltn-docs 14 BR-10 as changed on 2026-11-26 (replacing the decision of 2026-10-12 and D-1's alert): Sales
     * negotiates any valid price, but one more than 10% below the customer's own price waits for the Sales Manager, who
     * alone approves it - over HTTP, with security on. Server-side validation, the quote's price snapshot, audit and the
     * customer's own acceptance all stay.
     */
    @Test
    void aNegotiatedPriceFarBelowWaitsForTheSalesManagerAndOnlyTheCustomerAccepts() throws Exception {
        Buyer buyer = buyer("ACTIVE");
        String sku = ownSku(buyer);
        createPrice(buyer.customerId(), sku, tiers(Map.of(1, 10_000L))).andExpect(status().isCreated());
        CurrentUser salesUser = salesUser();

        // Invalid prices are refused on the server, whoever negotiated them.
        for (String invalid : List.of("0", "10.5", "-5")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> quotes.create(salesUser, quote(buyer, sku, invalid)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        }

        // 20% below the customer's price: Sales sends it, and it waits for the Sales Manager - still a draft.
        // What a send needs of its shipping (VC-2, VC-7, VC-9, VC-14): an address, a warehouse, surcharges, a budget.
        Quotes.QuoteView created = sendable().prepare(salesUser, quotes.create(salesUser, quote(buyer, sku, "8000")));
        assertThat(created.lines().getFirst().tiers()).extracting(t -> t.unitPrice().longValue()).containsExactly(8_000L);
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/sending").header("Authorization", "Bearer " + warehouse)
                        .contentType("application/json").content("{\"version\":" + created.version() + "}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/sending").header("Authorization", "Bearer " + sales)
                        .contentType("application/json").content("{\"version\":" + created.version() + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.priceReviewPending").value(true))
                .andExpect(jsonPath("$.data.priceReview.lines[0].tiers[0].source").value("CUSTOMER_PRICE"));
        mvc.perform(get("/api/v1/quotes/" + created.id()).header("Authorization", "Bearer " + buyer.token()))
                .andExpect(status().isNotFound());
        long waiting = quotes.get(salesUser, created.id()).version();
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/price-approval").header("Authorization", "Bearer " + sales)
                        .contentType("application/json").content("{\"version\":" + waiting + "}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/quotes/" + created.id() + "/price-approval").header("Authorization", "Bearer " + admin)
                        .contentType("application/json").content("{\"version\":" + waiting + "}"))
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
                .andExpect(jsonPath("$.data.lines[0].tiers[0].unitPrice").value(8_000));

        // The quote keeps its negotiated price when the customer's price changes (14 BR-06).
        prices.replace(buyer.customerId(), sku, List.of(tier(1, 9_000L)), null, 0);
        assertThat(quotes.get(salesUser, created.id()).lines().getFirst().tiers())
                .extracting(t -> t.unitPrice().longValue()).containsExactly(8_000L);
    }

    private Quotes.Create quote(Buyer buyer, String sku, String unitPrice) {
        return com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), buyer.customerId(),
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

    private static String path(UUID customerId, String sku) {
        return "/api/v1/catalog/customer-prices/" + customerId + "/" + sku;
    }

    private ResultActions createPrice(UUID customerId, String sku, String body) throws Exception {
        return mvc.perform(post(path(customerId, sku)).header("Authorization", "Bearer " + admin)
                .contentType("application/json").content(body));
    }

    private ResultActions order(Buyer buyer, List<Map<String, Object>> lines) throws Exception {
        return mvc.perform(post("/api/v1/orders").header("Authorization", "Bearer " + buyer.token())
                .contentType("application/json").content(mapper.writeValueAsString(Map.of(
                        "requestId", UUID.randomUUID(), "customerId", buyer.customerId(), "lines", lines))));
    }

    private static Map<String, Object> line(String sku, int quantity, long unitPrice) {
        return Map.of("sku", sku, "quantity", quantity, "unitPrice", unitPrice);
    }

    private String tiers(Map<Integer, Long> tiers) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        tiers.forEach((min, price) -> rows.add(Map.of("minQuantity", min, "unitPrice", price)));
        return mapper.writeValueAsString(Map.of("tiers", rows));
    }

    private String withVersion(String body, long version) throws Exception {
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(body);
        node.put("version", version);
        return mapper.writeValueAsString(node);
    }

    private static CustomerPriceService.TierInput tier(int min, long price) {
        return new CustomerPriceService.TierInput(min, BigDecimal.valueOf(price));
    }

    private static List<Object> race(List<Callable<Object>> attempts) throws Exception {
        var pool = Executors.newFixedThreadPool(attempts.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> attempt : attempts) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return attempt.call();
                    } catch (BusinessException refused) {
                        return refused;
                    }
                }));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> future : futures) outcomes.add(future.get(30, TimeUnit.SECONDS));
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * What a send needs since the shipping fee plan of 2026-12-01 - the delivery address, the origin warehouse, the
     * surcharges and a matching budget estimate (VC-2, VC-7, VC-9, VC-14) - made before each send here.
     */
    private com.stockflow.support.SendableQuotes sendable() {
        return new com.stockflow.support.SendableQuotes(quotes, freightBudgets, freightCustomers);
    }
}
