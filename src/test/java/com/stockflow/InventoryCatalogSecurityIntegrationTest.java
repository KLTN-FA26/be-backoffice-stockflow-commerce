package com.stockflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stockflow.common.security.RoleMatrixView;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.UpdateRolePermissionsCommand;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.TestTokens;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

/**
 * Real filter chain, JWT authority converter and permission aspects; only token decoding is
 * stubbed.
 */
@SecuredIntegrationTest
class InventoryCatalogSecurityIntegrationTest {
    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired IdentityService identity;
    @Autowired com.stockflow.catalog.internal.service.CatalogProjectionService projection;
    private static final String TEST_ROLE = "ACCOUNTANT";
    private List<String> originalPermissions;

    @BeforeEach
    void rememberPermissions() {
        originalPermissions =
                identity.roleMatrix(TEST_ROLE).groups().stream()
                        .flatMap(group -> group.resources().stream())
                        .flatMap(
                                resource ->
                                        resource.actions().stream()
                                                .filter(RoleMatrixView.ActionChip::granted)
                                                .map(
                                                        action ->
                                                                resource.code()
                                                                        + ":"
                                                                        + action.action().name()))
                        .toList();
    }

    @AfterEach
    void restorePermissions() {
        identity.updateRolePermissions(
                new UpdateRolePermissionsCommand(
                        TEST_ROLE, identity.roleMatrix(TEST_ROLE).version(), originalPermissions));
    }

    private String token(String permission) {
        identity.updateRolePermissions(
                new UpdateRolePermissionsCommand(
                        TEST_ROLE, identity.roleMatrix(TEST_ROLE).version(), List.of(permission)));
        return TestTokens.bearer(decoder, UUID.randomUUID(), java.util.Map.of("scope_level", "ALL"), TEST_ROLE);
    }

    private UUID product() {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(
                s ->
                        jdbc.update(
                                """
insert into product.products(id,code,name,status)
values (?,?,'Table','DRAFT')
""",
                                id,
                                "SEC-" + id.toString().toUpperCase(java.util.Locale.ROOT)));
        return id;
    }

    /**
     * The storefront page of one DRAFT variant of a new product: the product has no slug or SEO of its own any more,
     * a variant's page carries them (kltn-docs 13 chốt lại 2026-12-02, Q2), under the same {@code catalog-listings}
     * permission.
     */
    private String variantPage() {
        UUID id = product();
        UUID variant = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.update("insert into product.variants(id,product_id,sku,name,status,"
                + "attribute_signature) values (?,?,?,'Table','DRAFT','')", variant, id,
                "SECV-" + variant.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT)));
        return "/api/v1/products/" + id + "/variants/" + variant + "/ecommerce";
    }

    @Test
    void previouslyPublishedCanonicalProductAppearsWithoutRepublishing() throws Exception {
        UUID id = product();
        String sku = "BACKFILL-" + id.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        UUID variant = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            // Marked for the storefront (kltn-docs 13 BR-19), as the backfill leaves today's storefront.
            jdbc.update("insert into product.variants(id,product_id,sku,name,status,attribute_signature,published_at,"
                    + "published_by) values (?,?,?,'Backfill','PUBLISHED','',now(),'qa')", variant, id, sku);
            jdbc.update("""
                    insert into product.media(id,variant_id,url,is_published,published_at,published_by,created_by)
                    values (?,?,'https://example.test/backfill.jpg',true,now(),
                        md5('demo:user:approver')::uuid,md5('demo:user:editor')::uuid::text)
                    """, UUID.randomUUID(), variant);
            jdbc.update("""
                    update product.products set status='PUBLISHED',published_at=now()
                    where id=?
                    """, id);
        });
        var source = jdbc.queryForMap("select * from product.products where id=?", id);
        assertThat(jdbc.queryForObject("select count(*) from catalog.product_listing where product_id=?",
                Long.class, id)).isZero();
        projection.project(id);
        String authorization = token("product-products:READ");
        // The storefront shows its marked variant (kltn-docs 13 chốt lại 2026-12-02).
        String variantSlug = jdbc.queryForObject("select slug from product.variants where id=?", String.class, variant);
        mvc.perform(get("/api/v1/catalog/variants/" + variantSlug).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sku").value(sku))
                .andExpect(jsonPath("$.data.price").doesNotExist());
        mvc.perform(get("/api/v1/catalog/variants").param("q", sku).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.sku == '" + sku + "')]").isNotEmpty());
        assertThat(jdbc.queryForMap("select * from product.products where id=?", id)).isEqualTo(source);
        var listing = jdbc.queryForMap("select * from catalog.product_listing where product_id=?", id);
        var entry = jdbc.queryForMap("select * from catalog.catalog_entry where sku=?", sku);
        projection.project(id);
        assertThat(jdbc.queryForMap("select * from catalog.product_listing where product_id=?", id))
                .isEqualTo(listing);
        assertThat(jdbc.queryForMap("select * from catalog.catalog_entry where sku=?", sku)).isEqualTo(entry);
    }

    @Test
    void anonymousBrowsesTheStorefrontButNotStockTheStudioOrProductManagement() throws Exception {
        mvc.perform(get("/api/v1/catalog/variants")).andExpect(status().isOk());
        // Past the filter chain: the slug is what is not found.
        for (String page : List.of("", "/gallery", "/print-options")) {
            mvc.perform(get("/api/v1/catalog/variants/no-such-variant" + page)).andExpect(status().isNotFound());
        }
        mvc.perform(get("/api/v1/catalog/variants/no-such-variant/alternatives")).andExpect(status().isOk());
        for (String closed : List.of("/variants/no-such-variant/customization", "/designable-products",
                "/products/availability?sku=X", "/standard-prices")) {
            mvc.perform(get("/api/v1/catalog" + closed)).andExpect(status().isUnauthorized());
        }
        mvc.perform(get("/api/v1/products/" + UUID.randomUUID() + "/variants/" + UUID.randomUUID() + "/ecommerce"))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Availability is the customer portal's view: since SCRUM-450 it answers only a CUSTOMER linked
     * to an ACTIVE profile (kltn-docs 18 BR-01a), so any other signed-in identity gets 403 and uses
     * the inventory API instead. The positive case is B2bAccessIntegrationTest's and
     * B2bOnboardingIntegrationTest's.
     */
    @Test
    void authenticatedUserCanReadCatalogButAvailabilityIsForActiveCustomersOnly() throws Exception {
        String authorization = token("product-products:READ");
        mvc.perform(get("/api/v1/catalog/variants").header("Authorization", authorization))
                .andExpect(status().isOk());
        mvc.perform(
                        get("/api/v1/catalog/products/availability")
                                .param("sku", "LY-GIAY-DEMO-12OZ-XANH")
                                .header("Authorization", authorization))
                .andExpect(status().isForbidden());
    }

    @Test
    void readPermissionCannotEditOrPublish() throws Exception {
        String page = variantPage();
        String id = page.split("/")[4];
        String read = token("product-products:READ");
        mvc.perform(get(page).header("Authorization", read)).andExpect(status().isOk());
        mvc.perform(
                        put(page)
                                .header("Authorization", read)
                                .contentType("application/json")
                                .content("{\"version\":0,\"slug\":\"read-only\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/products/" + id + "/publication").header("Authorization", read))
                .andExpect(status().isForbidden());
    }

    /**
     * Role screens P-2 (V20270130000100): the slug and SEO are {@code catalog-listings:UPDATE}, the Sales Manager's,
     * no longer every product editor's - so a holder of that edits a draft variant's page, still cannot publish its
     * product, and the draft stays off the storefront.
     */
    @Test
    void updateCanEditButCannotPublishAndDraftRemainsPrivate() throws Exception {
        String page = variantPage();
        String id = page.split("/")[4];
        String update = token("catalog-listings:UPDATE");
        String slug = "private-" + id;
        mvc.perform(
                        put(page)
                                .header("Authorization", update)
                                .contentType("application/json")
                                .content("{\"version\":0,\"slug\":\"" + slug + "\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/products/" + id + "/publication").header("Authorization", update))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/catalog/variants/" + slug).header("Authorization", update))
                .andExpect(status().isNotFound());
    }

    @Test
    void approvePermissionDoesNotBypassPublicationPrerequisites() throws Exception {
        mvc.perform(
                        post("/api/v1/products/" + product() + "/publication")
                                .header("Authorization", token("product-products:APPROVE")))
                .andExpect(status().isConflict());
    }

    @Test
    void inventoryControlsRequireTheMatchingPermission() throws Exception {
        String path = "/api/v1/inventory/items/" + UUID.randomUUID() + "/logistics";
        String body =
                "{\"version\":0,\"unitOfMeasure\":\"EACH\",\"storageClass\":\"NORMAL\",\"requiresAdultSignature\":false}";
        mvc.perform(put(path).contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        put(path)
                                .header("Authorization", token("inventory-inventory-items:READ"))
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isForbidden());
    }

    @Test
    void systemAdminCanManageCatalogWithDatabasePermissions() throws Exception {
        String authorization = TestTokens.bearer(decoder, UUID.randomUUID(), "SYSTEM_ADMIN");
        String token = authorization.substring("Bearer ".length());
        mvc.perform(
                        put(variantPage())
                                .header("Authorization", authorization)
                                .contentType("application/json")
                                .content("{\"version\":0,\"slug\":\"admin-" + token.substring(0, 20) + "\"}"))
                .andExpect(status().isOk());
    }

    /** ADR-0008: a {@code permissions} claim is never read, so naming the very code the guard asks for grants nothing. */
    @Test
    void obsoletePermissionClaimCannotGrantCatalogWriteAccess() throws Exception {
        String authorization = TestTokens.bearer(decoder, UUID.randomUUID(),
                java.util.Map.of("permissions", List.of("catalog-listings:UPDATE", "product-products:UPDATE")));
        String token = authorization.substring("Bearer ".length());
        mvc.perform(
                        put(variantPage())
                                .header("Authorization", authorization)
                                .contentType("application/json")
                                .content("{\"version\":0,\"slug\":\"obsolete-" + token.substring(0, 20) + "\"}"))
                .andExpect(status().isForbidden());
    }
}
