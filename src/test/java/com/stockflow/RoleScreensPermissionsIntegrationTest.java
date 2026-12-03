package com.stockflow;

import com.stockflow.support.DemoData;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.TestTokens;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens §C-P (HOP-DONG-API-1; V20270130000100): every split or revoked permission, checked the way a caller who
 * held the old permission would meet it - a token of the system role, over HTTP, straight at the endpoint, with a body
 * that passes validation so the refusal is the guard's and not a 400. Permissions come from the role matrix in the
 * database (ADR-0008); only token decoding is stubbed.
 *
 * <p>That the migration moves the version of every role it touched, and of no other, is pinned on a real upgrade by
 * {@code RoleScreensPermissionsMigrationUpgradeTest} (ADR-0008).</p>
 *
 * <p>Not here: the accountant resending an invoice e-mail ({@code POST /einvoices/{id}/email} under
 * {@code einvoice-mails:UPDATE}, 200/202) belongs to the invoicing tests once P-3 switches that guard (A4).</p>
 */
@SecuredIntegrationTest
class RoleScreensPermissionsIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private String token(String role) {
        return TestTokens.bearer(decoder, UUID.randomUUID(), role);
    }

    private ResultActions as(String role, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", token(role)));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType("application/json").content(body);
    }

    /** A DRAFT product, as InventoryCatalogSecurityIntegrationTest makes one for its listing. */
    private UUID product() {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("insert into product.products(id,code,name,slug,status) "
                + "values (?,?,'Role screens',?,'DRAFT')", id, "RS-" + id.toString().toUpperCase(Locale.ROOT),
                "rs-" + id));
        return id;
    }

    /** A draft variant's storefront page: the slug and SEO are a variant's (kltn-docs 13 chốt lại 2026-12-02, Q2). */
    private String variantPage() {
        UUID id = product();
        UUID variant = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("insert into product.variants(id,product_id,sku,name,status,"
                + "attribute_signature) values (?,?,?,'Role screens','DRAFT','')", variant, id,
                "RSV-" + variant.toString().substring(0, 8).toUpperCase(Locale.ROOT)));
        return "/api/v1/products/" + id + "/variants/" + variant + "/ecommerce";
    }

    private static String brand() {
        return "{\"code\":\"RS" + UUID.randomUUID().toString().substring(0, 8) + "\",\"name\":\"Role screens\"}";
    }

    private static final String CATEGORY_UPDATE = "{\"name\":\"Role screens\",\"active\":true}";
    private static final String ON_SIGNING = "{\"installments\":[{\"name\":\"Ký\",\"percent\":100,"
            + "\"milestone\":\"ON_SIGNING\",\"dueDays\":0}]}";
    private static final String TRIAL = "{\"lines\":[{\"lengthMm\":400,\"widthMm\":300,\"heightMm\":300,"
            + "\"quantity\":1,\"totalWeightKg\":5}]}";

    private static String creditRequest() {
        return "{\"customerId\":\"" + DemoData.CUSTOMER_ID + "\",\"requestedLimit\":1000000,\"requestedTermDays\":30,"
                + "\"salesNote\":\"role screens\"}";
    }

    private static String loadEstimate() {
        return "{\"sources\":[{\"type\":\"ORDER\",\"id\":\"" + UUID.randomUUID() + "\"}]}";
    }

    // ---- P-1, P-2: brands, categories and the storefront listing -----------------------------------------------------

    @Test
    @DisplayName("P-1/P-2: Sales keep product-products:CREATE/UPDATE but no longer write brands, categories or the "
            + "storefront slug and SEO (403 on every taxonomy write and on a variant's PUT /ecommerce)")
    void salesNoLongerWriteTheTaxonomyOrTheListing() throws Exception {
        UUID someId = UUID.randomUUID();
        as("SALES_STAFF", json(post("/api/v1/brands"), brand())).andExpect(status().isForbidden());
        as("SALES_STAFF", json(put("/api/v1/brands/" + someId), "{\"name\":\"x\",\"active\":true}"))
                .andExpect(status().isForbidden());
        as("SALES_STAFF", json(post("/api/v1/categories"), "{\"code\":\"RS-CAT\",\"name\":\"x\"}"))
                .andExpect(status().isForbidden());
        as("SALES_STAFF", json(put("/api/v1/categories/" + someId), CATEGORY_UPDATE))
                .andExpect(status().isForbidden());
        as("SALES_STAFF", json(put("/api/v1/categories/" + someId + "/parent"), "{}"))
                .andExpect(status().isForbidden());
        as("SALES_STAFF", json(put(variantPage()), "{\"version\":0,\"slug\":\"rs-sales\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("P-1/P-2: the Sales Manager writes brands (product-taxonomy:CREATE) and the listing "
            + "(catalog-listings:UPDATE)")
    void theSalesManagerWritesBrandsAndTheListing() throws Exception {
        as("SALES_MANAGER", json(post("/api/v1/brands"), brand())).andExpect(status().isCreated());
        as("SALES_MANAGER", json(put(variantPage()),
                "{\"version\":0,\"slug\":\"rs-manager-" + UUID.randomUUID() + "\"}")).andExpect(status().isOk());
    }

    // ---- revokes -----------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("F1: the accountant no longer edits a customer's legal profile (403)")
    void theAccountantNoLongerEditsLegalProfiles() throws Exception {
        as("ACCOUNTANT", json(put("/api/v1/customers/" + DemoData.CUSTOMER_ID + "/legal-profile"), "{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("KE-HOACH §3.5: the Sales Manager no longer files a credit request nor gives Sales' opinion (403)")
    void theSalesManagerNoLongerFilesOrRecommendsCreditRequests() throws Exception {
        as("SALES_MANAGER", json(post("/api/v1/credit-requests"), creditRequest())).andExpect(status().isForbidden());
        as("SALES_MANAGER", json(post("/api/v1/credit-requests/" + UUID.randomUUID() + "/recommendation"),
                "{\"version\":0,\"note\":\"role screens\"}")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("KE-HOACH §3.5: the Sales Manager no longer creates or edits designs, nor closes a design project "
            + "quote request (403)")
    void theSalesManagerNoLongerWritesDesigns() throws Exception {
        as("SALES_MANAGER", json(post("/api/v1/designs/mine"), "{\"productId\":\"" + DemoData.PRODUCT_CUP
                + "\",\"sku\":\"" + DemoData.BLANK_CUP + "\",\"templateCode\":\"T1\",\"name\":\"Role screens\","
                + "\"projectId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden());
        as("SALES_MANAGER", json(put("/api/v1/designs/" + UUID.randomUUID() + "/name"),
                "{\"version\":0,\"name\":\"Role screens\"}")).andExpect(status().isForbidden());
        as("SALES_MANAGER", json(post("/api/v1/design-project-quote-requests/" + UUID.randomUUID() + "/closure"),
                "{\"reason\":\"Role screens\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("KE-HOACH §0 Q4: the Sales Manager no longer sets a default payment schedule (403)")
    void theSalesManagerNoLongerSetsPaymentSchedules() throws Exception {
        as("SALES_MANAGER", json(put("/api/v1/customers/" + DemoData.CUSTOMER_ID + "/payment-schedule"), ON_SIGNING))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("KE-HOACH §5: Sales no longer estimate loads, by order or on trial (403)")
    void salesNoLongerEstimateLoads() throws Exception {
        as("SALES_STAFF", json(post("/api/v1/fulfillment/load-estimates"), loadEstimate()))
                .andExpect(status().isForbidden());
        as("SALES_STAFF", json(post("/api/v1/fulfillment/load-estimates/trial"), TRIAL))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("KE-HOACH §2.5 / B3: Sales no longer read the warehouse capacity board (403)")
    void salesNoLongerReadTheCapacityBoard() throws Exception {
        as("SALES_STAFF", get("/api/v1/warehouse-capacity")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("B6: Sales no longer read the producer directory (403)")
    void salesNoLongerReadTheProducerDirectory() throws Exception {
        as("SALES_STAFF", get("/api/v1/producers")).andExpect(status().isForbidden());
    }

    // ---- tokens from before the migration ----------------------------------------------------------------------------

    @Test
    @DisplayName("ADR-0008: a token minted before V20270130000100, whose stale permissions claim still lists the old "
            + "grants, is refused like any other")
    void aTokenMintedBeforeTheMigrationIsStillRefused() throws Exception {
        String manager = TestTokens.bearer(decoder, UUID.randomUUID(), Map.of("permissions", List.of(
                "customer-payment-schedules:UPDATE", "customer-credit-requests:CREATE", "design-designs:CREATE")),
                "SALES_MANAGER");
        mvc.perform(json(put("/api/v1/customers/" + DemoData.CUSTOMER_ID + "/payment-schedule"), ON_SIGNING)
                .header("Authorization", manager)).andExpect(status().isForbidden());
        mvc.perform(json(post("/api/v1/credit-requests"), creditRequest()).header("Authorization", manager))
                .andExpect(status().isForbidden());

        String sales = TestTokens.bearer(decoder, UUID.randomUUID(), Map.of("permissions", List.of(
                "fulfillment-load-estimates:CREATE", "warehouse-capacity:READ", "sales-producers:READ",
                "product-taxonomy:CREATE", "catalog-listings:UPDATE")), "SALES_STAFF");
        mvc.perform(json(post("/api/v1/fulfillment/load-estimates/trial"), TRIAL).header("Authorization", sales))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/warehouse-capacity").header("Authorization", sales))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/producers").header("Authorization", sales)).andExpect(status().isForbidden());
        mvc.perform(json(post("/api/v1/brands"), brand()).header("Authorization", sales))
                .andExpect(status().isForbidden());

        String accountant = TestTokens.bearer(decoder, UUID.randomUUID(),
                Map.of("permissions", List.of("customer-legal-profiles:UPDATE")), "ACCOUNTANT");
        mvc.perform(json(put("/api/v1/customers/" + DemoData.CUSTOMER_ID + "/legal-profile"), "{}")
                .header("Authorization", accountant)).andExpect(status().isForbidden());
    }
}
