package com.stockflow.product;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.catalog.internal.service.CatalogProjectionService;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.support.Await;
import com.stockflow.support.DemoData;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.ProductFixtures;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SCRUM-461 and the product lifecycle of kltn-docs 01 §5 (chốt lại 2026-12-04, vòng đời mới: DRAFT → PUBLISHED ⇄
 * UNPUBLISHED → DISCONTINUED, no approval) over HTTP, through the real filter chain, the permission aspect and the
 * seeded role grants (SALES_MANAGER, SYSTEM_ADMIN, SALES_STAFF, WAREHOUSE_STAFF), against Postgres: the brand
 * publishing needs, the version a PUT quotes, unpublishing with a reason and publishing again (the variants follow),
 * discontinuing with a reason (warnings, never a refusal; variants OBSOLETE), the storefront's view of an UNPUBLISHED
 * product, deleting a draft, and the history. Every refusal is asserted by its exact {@code errorCode} and, where the
 * rule names one, its {@code fieldErrors}.
 *
 * <p>People are real {@code identity.app_user} rows, because the history and the published images name them; only
 * the token decoding is stubbed.</p>
 */
@SecuredProductionReceiptTest
class ProductLifecycleIntegrationTest {

    private static final String JSON = "application/json";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ProductService products;
    @Autowired com.stockflow.product.api.ProductPublication publication;
    @Autowired ProductionReceivables receivables;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired CatalogProjectionService projection;

    private UUID editorUser;
    private UUID adminUser;
    private String suffix;
    private ProductFixtures.Taxonomy tax;

    @BeforeEach
    void setUp() {
        editorUser = tx.execute(s -> ReferenceRows.user(entityManager));
        adminUser = tx.execute(s -> ReferenceRows.user(entityManager));
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        tax = ProductFixtures.taxonomy(taxonomy, suffix);
    }

    // ------------------------------------------------------------------ people and requests

    private String token(UUID user, String role) {
        String token = UUID.randomUUID().toString();
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + token;
    }

    /**
     * Product people: SALES_MANAGER has every product-products permission (create, update, approve - publish, unpublish
     * and discontinue - and delete); only it and SYSTEM_ADMIN write products (kltn-docs 01 §2, chốt lại 2026-12-04).
     */
    private String editor() {
        return token(editorUser, "SALES_MANAGER");
    }

    /** SYSTEM_ADMIN: the same product permissions as the Sales Manager. */
    private String admin() {
        return token(adminUser, "SYSTEM_ADMIN");
    }

    private ResultActions send(String method, String auth, String path, String body) throws Exception {
        var request = switch (method) {
            case "POST" -> post(path);
            case "PUT" -> put(path);
            case "DELETE" -> delete(path);
            default -> get(path);
        };
        request.header("Authorization", auth);
        if (body != null) {
            request.contentType(JSON).content(body);
        }
        return mvc.perform(request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    /** The status, with the body in the failure message: a refusal's code is what tells which rule spoke. */
    private static ResultActions expectStatus(ResultActions result, int http) throws Exception {
        var response = result.andReturn().getResponse();
        String body = response.getContentAsString();
        assertThat(response.getStatus()).as("HTTP status, body " + body).isEqualTo(http);
        return result;
    }

    private static void assertRefused(ResultActions result, int http, String errorCode) throws Exception {
        expectStatus(result, http).andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(errorCode));
    }

    private JsonNode product(UUID id) throws Exception {
        return data(send("GET", editor(), "/api/v1/products/" + id, null).andExpect(status().isOk()));
    }

    private long versionOf(UUID id) throws Exception {
        return product(id).path("version").asLong();
    }

    private String createBody(String code, UUID brand, UUID category) {
        return """
                {"code":"%s","name":"Product %s","taxClass":"STANDARD"%s%s}"""
                .formatted(code, code, brand == null ? "" : ",\"brandId\":\"" + brand + "\"",
                        category == null ? "" : ",\"categoryId\":\"" + category + "\"");
    }

    /** A product made through the module's own service and published, its default variant PUBLISHED with it. */
    private ProductSummary publishedProduct() {
        String code = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        return ProductFixtures.published(products, publication, jdbc, tx, tax, code, editorUser);
    }

    private ProductSummary draftProduct() {
        return ProductFixtures.draft(products, tax, UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
    }

    /** A production order sent for 2 cartons of 10 of a SKU of the product, not received at all yet. */
    private ProductionReceivables.Receivable openProductionOrder(ProductSummary product) {
        UUID variant = jdbc.queryForObject("SELECT id FROM product.variants WHERE product_id = ? AND is_default",
                UUID.class, product.productId());
        return receivables.sentFor(new ReferenceRows.ProductRow(product.productId(), variant, product.code()),
                DemoData.WAREHOUSE_HCM, 2, 10);
    }

    /** A placed order with one line of {@code sku}, in the given status. */
    private UUID orderWithLine(String sku, String status) {
        return tx.execute(s -> ReferenceRows.orderWithLine(entityManager, sku, status, DemoData.CUSTOMER_ID, editorUser,
                DemoData.WAREHOUSE_HCM));
    }

    private static String reasonAndVersion(String reason, long version) {
        return "{\"reason\":\"%s\",\"version\":%d}".formatted(reason, version);
    }

    private static String reason(String reason) {
        return "{\"reason\":\"%s\"}".formatted(reason);
    }

    private String variantStatuses(UUID productId) {
        return String.join(",", jdbc.queryForList("SELECT status || ':' || coalesce(unpublished_cause, '-') "
                + "FROM product.variants WHERE product_id = ? ORDER BY position, sku", String.class, productId));
    }

    // ------------------------------------------------------------------ publishing needs a brand

    @Test
    @DisplayName("a DRAFT is saved without a brand, but publishing it is 409 PRODUCT_BRAND_REQUIRED naming brandId;"
            + " with one it publishes at once, no approval (01 §5, BR-05)")
    void brandIsRequiredToPublish() throws Exception {
        JsonNode created = data(send("POST", editor(), "/api/v1/products", createBody("BRD-" + suffix, null, tax.categoryId()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.status").value("DRAFT")));
        UUID id = UUID.fromString(created.path("productId").asText());
        String publish = "/api/v1/products/" + id + "/publication";

        assertRefused(send("POST", editor(), publish, null), 409, "PRODUCT_BRAND_REQUIRED");
        send("POST", editor(), publish, null)
                .andExpect(jsonPath("$.fieldErrors[0].field").value("brandId"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("PRODUCT_BRAND_REQUIRED"))
                .andExpect(jsonPath("$.fieldErrors[0].message").isNotEmpty());
        assertThat(product(id).path("status").asText()).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.product_change_log WHERE product_id = ? "
                + "AND change_type = 'PUBLISHED'", Long.class, id)).isZero();

        String update = """
                {"name":"Product","taxClass":"STANDARD","brandId":"%s","categoryId":"%s","version":%d}"""
                .formatted(tax.brandId(), tax.categoryId(), created.path("version").asLong());
        send("PUT", editor(), "/api/v1/products/" + id, update).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.brandId").value(tax.brandId().toString()));
        // Sales Staff read products and write none (01 §2, chốt lại 2026-12-04).
        assertRefused(send("POST", token(UUID.randomUUID(), "SALES_STAFF"), publish, null), 403, "FORBIDDEN");
        send("POST", editor(), publish, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variantsLeftUnpublished.length()").value(0));

        JsonNode published = product(id);
        assertThat(published.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(published.path("publishedAt").asText()).isNotEmpty();
        assertThat(published.path("categoryName").asText()).isEqualTo("Category " + suffix);
        for (String gone : List.of("submittedBy", "submittedByName", "approvedBy", "approvedByName", "canApprove",
                "rejectionReason", "suspendReason")) {
            assertThat(published.has(gone)).as(gone + " is gone with the approval").isFalse();
        }
        assertThat(variantStatuses(id)).as("its DRAFT variant is published on its own").isEqualTo("DRAFT:-");
        // The list row carries the same.
        send("GET", admin(), "/api/v1/products?q=BRD-" + suffix, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].productId").value(id.toString()))
                .andExpect(jsonPath("$.data.items[0].status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.items[0].categoryName").value("Category " + suffix));
        // The approval endpoints are gone.
        for (String gone : List.of("submission", "approval", "rejection", "suspension", "resumption")) {
            assertThat(send("POST", editor(), "/api/v1/products/" + id + "/" + gone, "{}").andReturn().getResponse()
                    .getStatus()).as(gone).isIn(404, 405);
        }
    }

    // ------------------------------------------------------------------ PUT with a version

    @Test
    @DisplayName("PUT quotes the version it read: missing is 400, stale is 409 OPTIMISTIC_LOCK, a non-draft is 409")
    void putNeedsTheVersionItRead() throws Exception {
        ProductSummary draft = draftProduct();
        String path = "/api/v1/products/" + draft.productId();
        String withoutVersion = """
                {"name":"Renamed","taxClass":"STANDARD","brandId":"%s","categoryId":"%s"}"""
                .formatted(tax.brandId(), tax.categoryId());
        assertRefused(send("PUT", editor(), path, withoutVersion), 400, "VALIDATION_FAILED");
        send("PUT", editor(), path, withoutVersion).andExpect(jsonPath("$.fieldErrors[0].field").value("version"));

        String update = """
                {"name":"Renamed","taxClass":"STANDARD","brandId":"%s","categoryId":"%s","version":%d}""";
        JsonNode first = data(send("PUT", editor(), path, update.formatted(tax.brandId(), tax.categoryId(), draft.version()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("Renamed")));
        assertThat(first.path("version").asLong()).isGreaterThan(draft.version());

        // The version the caller read is now stale.
        assertRefused(send("PUT", editor(), path, update.formatted(tax.brandId(), tax.categoryId(), draft.version())),
                409, "OPTIMISTIC_LOCK");
        // The current one passes the version check, and a published product is then refused on its status (BR-13).
        ProductSummary published = publishedProduct();
        assertRefused(send("PUT", editor(), "/api/v1/products/" + published.productId(),
                update.formatted(tax.brandId(), tax.categoryId(), published.version())),
                409, "INVALID_PRODUCT_STATUS_TRANSITION");
        assertRefused(send("PUT", editor(), "/api/v1/products/" + UUID.randomUUID(),
                update.formatted(tax.brandId(), tax.categoryId(), 0)), 404, "PRODUCT_NOT_FOUND");
    }

    // ------------------------------------------------------------------ unpublish / publish again

    @Test
    @DisplayName("unpublish with a reason: UNPUBLISHED with when and why, its variants off with it (cause PRODUCT);"
            + " publishing it again brings them back; each refusal by its code (01 §4.9)")
    void unpublishAndPublishAgain() throws Exception {
        ProductSummary published = publishedProduct();
        UUID id = published.productId();
        String unpublish = "/api/v1/products/" + id + "/unpublication";
        String publish = "/api/v1/products/" + id + "/publication";

        assertRefused(send("POST", token(UUID.randomUUID(), "SALES_STAFF"), unpublish, reason("recall")), 403, "FORBIDDEN");
        assertRefused(send("POST", token(UUID.randomUUID(), "WAREHOUSE_STAFF"), unpublish, reason("recall")), 403,
                "FORBIDDEN");
        assertRefused(send("POST", editor(), unpublish, null), 400, "MALFORMED_REQUEST");
        assertRefused(send("POST", editor(), unpublish, "{}"), 400, "VALIDATION_FAILED");
        send("POST", editor(), unpublish, "{}").andExpect(jsonPath("$.fieldErrors[0].field").value("reason"));
        assertRefused(send("POST", editor(), unpublish, reason("x".repeat(501))), 400, "VALIDATION_FAILED");
        assertRefused(send("POST", editor(), "/api/v1/products/" + draftProduct().productId() + "/unpublication",
                reason("recall")), 409, "INVALID_PRODUCT_STATUS_TRANSITION");
        assertThat(product(id).path("status").asText()).as("nothing above changed anything").isEqualTo("PUBLISHED");

        send("POST", editor(), unpublish, reason("Nha cung cap thu hoi")).andExpect(status().isOk());
        JsonNode unpublished = product(id);
        assertThat(unpublished.path("status").asText()).isEqualTo("UNPUBLISHED");
        assertThat(unpublished.path("unpublishReason").asText()).isEqualTo("Nha cung cap thu hoi");
        assertThat(unpublished.path("unpublishedAt").asText()).isNotEmpty();
        assertThat(unpublished.path("publishedAt").asText()).as("when it last went up is kept").isNotEmpty();
        assertThat(variantStatuses(id)).isEqualTo("UNPUBLISHED:PRODUCT");
        assertRefused(send("POST", editor(), unpublish, reason("again")), 409, "INVALID_PRODUCT_STATUS_TRANSITION");

        send("POST", admin(), publish, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variantsLeftUnpublished.length()").value(0));
        JsonNode again = product(id);
        assertThat(again.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(again.has("unpublishReason")).isFalse();
        assertThat(again.has("unpublishedAt")).isFalse();
        assertThat(variantStatuses(id)).as("its own image still published: back with the product")
                .isEqualTo("PUBLISHED:-");
        send("POST", editor(), publish, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variantsLeftUnpublished.length()").value(0));
    }

    // ------------------------------------------------------------------ discontinue

    @Test
    @DisplayName("discontinue with an open production order line and an unshipped order: 200 with both warnings and the documents")
    void discontinueWarnsAndNeverRefuses() throws Exception {
        ProductSummary published = publishedProduct();
        UUID id = published.productId();
        ProductionReceivables.Receivable production = openProductionOrder(published);
        // Orders name a customer's own SKU of the product (product.customer_skus since V20270105000100).
        String sku = production.first().sku();
        UUID order = orderWithLine(sku, "CONFIRMED");
        String orderNumber = jdbc.queryForObject("SELECT order_number FROM ordering.customer_order WHERE id = ?", String.class, order);

        // Who may discontinue: product-products:APPROVE, the Sales Manager and the System Admin (kltn-docs 01 §2, §5,
        // chốt lại 2026-12-04; product-lifecycle is retired). WAREHOUSE_STAFF and SALES_STAFF may not.
        String path = "/api/v1/products/" + id + "/discontinuation";
        String body = reasonAndVersion("Het dong san pham", published.version());
        assertRefused(send("POST", token(UUID.randomUUID(), "WAREHOUSE_STAFF"), path, body), 403, "FORBIDDEN");
        assertRefused(send("POST", token(UUID.randomUUID(), "SALES_STAFF"), path, body), 403, "FORBIDDEN");
        mvc.perform(post(path).contentType(JSON).content(body)).andExpect(status().isUnauthorized());

        send("POST", editor(), path, body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"))
                .andExpect(jsonPath("$.data.productId").value(id.toString()))
                .andExpect(jsonPath("$.data.discontinueReason").value("Het dong san pham"))
                .andExpect(jsonPath("$.data.discontinuedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.warnings.length()").value(2))
                .andExpect(jsonPath("$.data.warnings[0]").value("OPEN_PRODUCTION_ORDER_LINES"))
                .andExpect(jsonPath("$.data.warnings[1]").value("UNSHIPPED_ORDER_LINES"))
                // The production order's own sales order is an unshipped order line of the SKU too.
                .andExpect(jsonPath("$.data.openReferences.length()").value(3))
                .andExpect(jsonPath("$.data.openReferencesTruncated").value(false))
                .andExpect(jsonPath("$.data.openReferences[?(@.kind == 'PRODUCTION_ORDER_LINE')].documentNumber")
                        .value(production.productionCode()))
                .andExpect(jsonPath("$.data.openReferences[?(@.kind == 'PRODUCTION_ORDER_LINE')].documentId")
                        .value(production.productionOrderId().toString()))
                .andExpect(jsonPath("$.data.openReferences[?(@.kind == 'SALES_ORDER_LINE')].documentNumber")
                        .value(org.hamcrest.Matchers.hasItem(orderNumber)))
                .andExpect(jsonPath("$.data.openReferences[?(@.kind == 'SALES_ORDER_LINE')].sku")
                        .value(org.hamcrest.Matchers.hasItem(sku)));

        // Every variant, the default one included, is OBSOLETE (docs 01 §5.2); the documents are untouched.
        assertThat(jdbc.queryForList("SELECT status FROM product.variants WHERE product_id = ?", String.class, id))
                .containsOnly("OBSOLETE");
        // So is every customer's own SKU of the product - its own table now, retired with the product all the same,
        // with the product's reason in the history.
        assertThat(jdbc.queryForList("SELECT status FROM product.customer_skus WHERE product_id = ?", String.class, id))
                .isNotEmpty().containsOnly("OBSOLETE");
        assertThat(jdbc.queryForObject("SELECT obsoleted_at IS NOT NULL FROM product.customer_skus WHERE sku = ?",
                Boolean.class, sku)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM product.product_change_log l JOIN product.customer_skus c ON c.id = l.subject_id
                 WHERE c.sku = ? AND l.change_type = 'VARIANT_STATUS' AND l.to_status = 'OBSOLETE'
                   AND l.reason = 'Het dong san pham'""", Long.class, sku)).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class, order))
                .isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT discontinue_reason FROM product.products WHERE id = ?", String.class, id))
                .isEqualTo("Het dong san pham");
    }

    @Test
    @DisplayName("discontinue refusals: body, reason, version and status, each by its exact code and field; a draft"
            + " may be discontinued")
    void discontinueRefusals() throws Exception {
        ProductSummary published = publishedProduct();
        String path = "/api/v1/products/" + published.productId() + "/discontinuation";

        // The reason is required (docs 01 §5.2).
        assertRefused(send("POST", admin(), path, null), 400, "MALFORMED_REQUEST");
        assertRefused(send("POST", admin(), path, "{}"), 400, "VALIDATION_FAILED");
        JsonNode both = body(send("POST", admin(), path, "{}"));
        assertThat(both.path("fieldErrors")).extracting(f -> f.path("field").asText()).containsExactlyInAnyOrder("reason", "version");
        assertRefused(send("POST", admin(), path, "{\"reason\":\"  \",\"version\":%d}".formatted(published.version())),
                400, "VALIDATION_FAILED");
        send("POST", admin(), path, "{\"reason\":\"  \",\"version\":%d}".formatted(published.version()))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reason"));
        assertRefused(send("POST", admin(), path, reasonAndVersion("x".repeat(501), published.version())), 400, "VALIDATION_FAILED");
        assertRefused(send("POST", admin(), path, reasonAndVersion("end", published.version() + 5)), 409, "OPTIMISTIC_LOCK");
        assertRefused(send("POST", admin(), "/api/v1/products/" + UUID.randomUUID() + "/discontinuation",
                reasonAndVersion("end", 0)), 404, "PRODUCT_NOT_FOUND");
        // Nothing above changed anything.
        assertThat(product(published.productId()).path("status").asText()).isEqualTo("PUBLISHED");

        // A draft never published may be discontinued too (01 §4.9 step 3); a discontinued product cannot be
        // discontinued again.
        ProductSummary draft = draftProduct();
        send("POST", admin(), "/api/v1/products/" + draft.productId() + "/discontinuation",
                reasonAndVersion("abandoned", draft.version())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));
        assertThat(variantStatuses(draft.productId())).isEqualTo("OBSOLETE:-");
        send("POST", admin(), path, reasonAndVersion("end of line", published.version()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.warnings.length()").value(0))
                .andExpect(jsonPath("$.data.openReferences.length()").value(0));
        assertRefused(send("POST", admin(), path, reasonAndVersion("again", versionOf(published.productId()))),
                409, "INVALID_PRODUCT_STATUS_TRANSITION");
        // Two screens discontinue the same product: the second quotes the version the first read.
        assertRefused(send("POST", admin(), path, reasonAndVersion("again", published.version())), 409, "OPTIMISTIC_LOCK");
    }

    @Test
    @DisplayName("an unpublished product can still be discontinued, and a discontinued one cannot be published again")
    void discontinueFromUnpublished() throws Exception {
        ProductSummary published = publishedProduct();
        UUID id = published.productId();
        send("POST", editor(), "/api/v1/products/" + id + "/unpublication", reason("recall")).andExpect(status().isOk());

        send("POST", editor(), "/api/v1/products/" + id + "/discontinuation",
                reasonAndVersion("supplier gone", versionOf(id)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISCONTINUED"))
                .andExpect(jsonPath("$.data.unpublishReason").value("recall"));
        assertThat(variantStatuses(id)).isEqualTo("OBSOLETE:-");
        assertRefused(send("POST", editor(), "/api/v1/products/" + id + "/publication", null), 409,
                "INVALID_PRODUCT_STATUS_TRANSITION");
    }

    /**
     * A PUBLISHED product with a published image, made by SQL the way the catalog tests make one, and a customer
     * ({@code buyer}) with a price of its own on the product's variant, kept from before 4B-2: the one price checkout
     * still reads since 5-3 (no base price, kltn-docs 13 BR-04).
     */
    private record Published(UUID id, String sku, String slug, UUID buyer) {
    }

    private Published publishedProduct(String tag) {
        UUID id = Identifiers.newId();
        UUID variant = Identifiers.newId();
        String sku = tag + "-" + suffix;
        String slug = tag.toLowerCase(Locale.ROOT) + "-" + suffix.toLowerCase(Locale.ROOT);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO product.products (id, code, name, status, brand_id, tax_class, published_at, version,
                        created_at)
                    VALUES (?, ?, 'Published', 'PUBLISHED', ?, 'STANDARD', NOW(), 0, NOW())""", id, sku, tax.brandId());
            jdbc.update("INSERT INTO product.product_categories (id, product_id, category_id, is_primary) VALUES (?, ?, ?, true)",
                    Identifiers.newId(), id, tax.categoryId());
            // On the storefront (kltn-docs 13 BR-19): PUBLISHED, with a published image of its own.
            jdbc.update("INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, "
                    + "published_at, published_by) VALUES (?, ?, ?, 'Published', 'PUBLISHED', TRUE, 'DEFAULT', now(), 'qa')",
                    variant, id, sku);
            jdbc.update("""
                    INSERT INTO product.media (id, variant_id, url, is_published, published_at, published_by, created_by)
                    VALUES (?, ?, 'https://example.test/pub.jpg', true, NOW(), md5('demo:user:approver')::uuid,
                            md5('demo:user:editor')::uuid::text)""", Identifiers.newId(), variant);
        });
        UUID buyer = tx.execute(s -> ReferenceRows.customer(entityManager));
        projection.project(id);
        return new Published(id, sku, slug, buyer);
    }

    private void awaitCatalogHides(Published product) {
        Await.until("the catalog hides " + product.sku(), Duration.ofSeconds(20), () ->
                !jdbc.queryForObject("SELECT published FROM catalog.catalog_entry WHERE sku = ?", Boolean.class, product.sku())
                        && !jdbc.queryForObject("SELECT enabled FROM catalog.product_listing WHERE product_id = ?",
                        Boolean.class, product.id()));
    }

    private void awaitCatalogShows(Published product) {
        Await.until("the catalog shows " + product.sku(), Duration.ofSeconds(20), () ->
                jdbc.queryForObject("SELECT published FROM catalog.catalog_entry WHERE sku = ?", Boolean.class, product.sku())
                        && jdbc.queryForObject("SELECT enabled FROM catalog.product_listing WHERE product_id = ?",
                        Boolean.class, product.id()));
    }

    @Test
    @DisplayName("a discontinued PUBLISHED product leaves the storefront and new purchases, and its catalog rows are hidden")
    void discontinuedProductIsHiddenFromTheCatalog() throws Exception {
        Published product = publishedProduct("DISC");
        String shopper = token(UUID.randomUUID(), "SALES_STAFF");
        send("GET", shopper, "/api/v1/catalog/variants/" + product.slug(), null).andExpect(status().isOk());

        send("POST", admin(), "/api/v1/products/" + product.id() + "/discontinuation",
                reasonAndVersion("end of line", versionOf(product.id()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));

        assertRefused(send("GET", shopper, "/api/v1/catalog/variants/" + product.slug(), null), 404, "NOT_FOUND");
        send("GET", shopper, "/api/v1/catalog/variants?size=100", null)
                .andExpect(jsonPath("$.data.items[?(@.slug == '" + product.slug() + "')]").isEmpty());
        assertThat(products.purchasability(Set.of(product.sku())).get(product.sku().toUpperCase()))
                .isEqualTo(Purchasability.PRODUCT_DISCONTINUED);
        awaitCatalogHides(product);
        // Terminal: it cannot come back through the catalog either.
        assertRefused(send("POST", editor(), "/api/v1/products/" + product.id() + "/publication", null), 409,
                "INVALID_PRODUCT_STATUS_TRANSITION");
    }

    @Test
    @DisplayName("an unpublished product leaves the storefront and new purchases, its variant off with it; publishing it"
            + " again brings both back (01 §4.9, 13 BR-19, chốt lại 2026-12-04)")
    void unpublishedProductIsHiddenFromTheCatalog() throws Exception {
        Published product = publishedProduct("UNPB");
        UUID id = product.id();
        String sku = product.sku();
        String slug = product.slug();
        String shopper = token(UUID.randomUUID(), "SALES_STAFF");
        send("GET", shopper, "/api/v1/catalog/variants/" + slug, null).andExpect(status().isOk());
        send("GET", shopper, "/api/v1/catalog/variants?size=100", null)
                .andExpect(jsonPath("$.data.items[?(@.slug == '" + slug + "')]").isNotEmpty());
        assertThat(products.purchasability(Set.of(sku)).get(sku.toUpperCase())).isEqualTo(Purchasability.PURCHASABLE);

        send("POST", editor(), "/api/v1/products/" + id + "/unpublication", reason("recall")).andExpect(status().isOk());
        assertThat(product(id).path("publishedAt").asText()).isNotEmpty();

        // At once: the detail page, the list and the checkout look at the product's own status.
        assertRefused(send("GET", shopper, "/api/v1/catalog/variants/" + slug, null), 404, "NOT_FOUND");
        send("GET", shopper, "/api/v1/catalog/variants?size=100", null)
                .andExpect(jsonPath("$.data.items[?(@.slug == '" + slug + "')]").isEmpty());
        assertThat(products.purchasability(Set.of(sku)).get(sku.toUpperCase()))
                .isEqualTo(Purchasability.PRODUCT_NOT_PUBLISHED);
        // And the catalog's own rows follow, once it has been told (CatalogListingChanged).
        awaitCatalogHides(product);
        UUID variant = jdbc.queryForObject("SELECT id FROM product.variants WHERE product_id = ? AND is_default",
                UUID.class, id);
        assertThat(variantStatuses(id)).as("off the storefront with its product").isEqualTo("UNPUBLISHED:PRODUCT");
        assertRefused(send("POST", editor(), "/api/v1/products/" + id + "/variants/" + variant + "/publication", null),
                409, "PRODUCT_NOT_PUBLISHED");

        send("POST", editor(), "/api/v1/products/" + id + "/publication", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variantsLeftUnpublished.length()").value(0));
        awaitCatalogShows(product);
        send("GET", shopper, "/api/v1/catalog/variants/" + slug, null).andExpect(status().isOk());
        assertThat(product(id).path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(variantStatuses(id)).isEqualTo("PUBLISHED:-");
        assertThat(products.purchasability(Set.of(sku)).get(sku.toUpperCase())).isEqualTo(Purchasability.PURCHASABLE);
    }

    // ------------------------------------------------------------------ delete

    @Test
    @DisplayName("DELETE a DRAFT: 204, the product and its variant are gone (a variant has no inventory item); GET is 404")
    void deleteDraft() throws Exception {
        ProductSummary draft = draftProduct();
        UUID id = draft.productId();
        String sku = draft.code();
        // A catalogue variant is never stocked and has no item (V20270105000100).
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.inventory_items WHERE sku = ?", Long.class, sku)).isZero();
        String path = "/api/v1/products/" + id + "?version=" + draft.version();

        // product-products:DELETE: SALES_MANAGER and SYSTEM_ADMIN have it; SALES_STAFF and WAREHOUSE_STAFF do not.
        assertRefused(send("DELETE", token(UUID.randomUUID(), "WAREHOUSE_STAFF"), path, null), 403, "FORBIDDEN");
        assertRefused(send("DELETE", token(UUID.randomUUID(), "SALES_STAFF"), path, null), 403, "FORBIDDEN");
        mvc.perform(delete(path)).andExpect(status().isUnauthorized());
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + id, null), 400, "VALIDATION_FAILED");
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + id + "?version=" + (draft.version() + 1), null),
                409, "OPTIMISTIC_LOCK");
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + UUID.randomUUID() + "?version=0", null),
                404, "PRODUCT_NOT_FOUND");
        assertThat(product(id).path("status").asText()).isEqualTo("DRAFT");

        send("DELETE", admin(), path, null).andExpect(status().isNoContent());

        assertRefused(send("GET", editor(), "/api/v1/products/" + id, null), 404, "PRODUCT_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.variants WHERE product_id = ?", Long.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.inventory_items WHERE sku = ?", Long.class, sku)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.product_change_log WHERE product_id = ?", Long.class, id)).isZero();
        // The audit trail is what is left: who deleted what (DELETE is a security-relevant action).
        Await.until("the delete is audited", Duration.ofSeconds(10), () -> jdbc.queryForObject("""
                SELECT count(*) FROM platform.audit_log WHERE resource_type = 'product' AND resource_id = ?
                   AND action = 'DELETE' AND outcome = 'SUCCESS'""", Long.class, id.toString()) == 1);
    }

    @Test
    @DisplayName("a product that is not a draft is 409 PRODUCT_NOT_DELETABLE, whatever its status (01 BR-02)")
    void deleteRefusedWhenNotADraft() throws Exception {
        ProductSummary published = publishedProduct();
        UUID id = published.productId();
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + id + "?version=" + published.version(), null),
                409, "PRODUCT_NOT_DELETABLE");

        send("POST", editor(), "/api/v1/products/" + id + "/unpublication", reason("recall")).andExpect(status().isOk());
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + id + "?version=" + versionOf(id), null),
                409, "PRODUCT_NOT_DELETABLE");
        send("POST", admin(), "/api/v1/products/" + id + "/discontinuation",
                reasonAndVersion("end", versionOf(id))).andExpect(status().isOk());
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + id + "?version=" + versionOf(id), null),
                409, "PRODUCT_NOT_DELETABLE");
        // Everything is still there: the refusal changed nothing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.variants WHERE sku = ?", Long.class,
                published.code())).isOne();
    }

    @Test
    @DisplayName("a draft a design already points at is 409 PRODUCT_IN_USE and kept whole")
    void deleteInUseDraft() throws Exception {
        ProductSummary inUse = draftProduct();
        UUID design = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts,
                    project_id)
                VALUES (?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?)""",
                        design, DemoData.CUSTOMER_ID, inUse.productId(),
                        ReferenceRows.designProject(jdbc, DemoData.CUSTOMER_ID)));
        assertRefused(send("DELETE", editor(), "/api/v1/products/" + inUse.productId() + "?version=" + inUse.version(), null),
                409, "PRODUCT_IN_USE");
        // The whole deletion was undone.
        assertThat(product(inUse.productId()).path("status").asText()).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.variants WHERE product_id = ?", Long.class, inUse.productId())).isOne();
    }

    // ------------------------------------------------------------------ open references

    @Test
    @DisplayName("GET open-references lists what still refers to the SKUs; READ permission, 404 for an unknown product")
    void openReferencesEndpoint() throws Exception {
        ProductSummary published = publishedProduct();
        String path = "/api/v1/products/" + published.productId() + "/open-references";
        send("GET", editor(), path, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.references.length()").value(0))
                .andExpect(jsonPath("$.data.truncated").value(false));

        ProductionReceivables.Receivable production = openProductionOrder(published);
        // Orders name the customer's own SKU of the product, which its open references are found through.
        String sku = production.first().sku();
        UUID order = orderWithLine(sku, "IN_PRODUCTION");
        orderWithLine(sku, "SHIPPED");   // shipped: nothing left to fulfil, not listed
        // 4B-5: a DRAFT order is made from an accepted quote, its contract being drawn up - it will ship the SKU.
        UUID drafted = orderWithLine(sku, "DRAFT");
        orderWithLine(sku, "CANCELLED");

        send("GET", token(UUID.randomUUID(), "SALES_STAFF"), path, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.references.length()").value(4))
                .andExpect(jsonPath("$.data.references[?(@.kind == 'PRODUCTION_ORDER_LINE')].documentId")
                        .value(production.productionOrderId().toString()))
                .andExpect(jsonPath("$.data.references[?(@.kind == 'SALES_ORDER_LINE')].documentId")
                        .value(org.hamcrest.Matchers.hasItems(order.toString(), drafted.toString())));
        assertRefused(send("GET", token(UUID.randomUUID(), "WAREHOUSE_STAFF"), path, null), 403, "FORBIDDEN");
        assertRefused(send("GET", editor(), "/api/v1/products/" + UUID.randomUUID() + "/open-references", null),
                404, "PRODUCT_NOT_FOUND");
    }

    // ------------------------------------------------------------------ history

    @Test
    @DisplayName("GET versions: the status moves with from, to and reason, and the variants' moves, newest first")
    void versionsShowStatusMovesWithReasonAndVariants() throws Exception {
        ProductSummary published = publishedProduct();
        UUID id = published.productId();
        send("POST", editor(), "/api/v1/products/" + id + "/unpublication", reason("recall")).andExpect(status().isOk());
        send("POST", editor(), "/api/v1/products/" + id + "/publication", null).andExpect(status().isOk());
        send("POST", admin(), "/api/v1/products/" + id + "/discontinuation",
                reasonAndVersion("end of line", versionOf(id))).andExpect(status().isOk());

        JsonNode page = data(send("GET", token(UUID.randomUUID(), "SALES_STAFF"), "/api/v1/products/" + id + "/versions", null)
                .andExpect(status().isOk()));
        List<String> moves = new java.util.ArrayList<>();
        page.path("items").forEach(item -> moves.add(item.path("changeType").asText() + ":"
                + item.path("fromStatus").asText("-") + ">" + item.path("toStatus").asText("-")));
        // Newest first. A product's move and its variants' are written in one transaction: unpublishing takes the
        // variants off first, publishing puts the product up first, discontinuing retires the variants first.
        assertThat(moves).containsExactly(
                "DISCONTINUED:PUBLISHED>DISCONTINUED",
                "VARIANT_STATUS:PUBLISHED>OBSOLETE",
                "VARIANT_STATUS:UNPUBLISHED>PUBLISHED",
                "PUBLISHED:UNPUBLISHED>PUBLISHED",
                "UNPUBLISHED:PUBLISHED>UNPUBLISHED",
                "VARIANT_STATUS:PUBLISHED>UNPUBLISHED",
                "VARIANT_STATUS:DRAFT>PUBLISHED",
                "PUBLISHED:DRAFT>PUBLISHED",
                "CREATED:->DRAFT");

        JsonNode discontinued = page.path("items").get(0);
        assertThat(discontinued.path("subjectType").asText()).isEqualTo("PRODUCT");
        assertThat(discontinued.path("reason").asText()).isEqualTo("end of line");
        assertThat(discontinued.path("actorName").asText()).startsWith("test-");
        assertThat(discontinued.path("action").asText()).isEqualTo("TRANSITION");
        assertThat(discontinued.path("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(discontinued.path("occurredAt").asText()).isNotEmpty();
        JsonNode variantMove = page.path("items").get(1);
        assertThat(variantMove.path("subjectType").asText()).isEqualTo("VARIANT");
        assertThat(variantMove.path("subjectId").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT id FROM product.variants WHERE product_id = ?", UUID.class, id).toString());
        assertThat(variantMove.path("reason").asText()).isEqualTo("end of line");
        JsonNode unpublication = page.path("items").get(4);
        assertThat(unpublication.path("reason").asText()).isEqualTo("recall");
        assertThat(unpublication.path("action").asText()).isEqualTo("TRANSITION");
        assertThat(page.path("items").get(5).path("reason").asText()).as("the variant went with the product's reason")
                .isEqualTo("recall");
        // The product's creation is the oldest entry, by whoever created it (the system here: no user in a service call).
        assertThat(page.path("items").get(8).path("actorName").asText()).isEqualTo("system");

        assertRefused(send("GET", token(UUID.randomUUID(), "WAREHOUSE_STAFF"), "/api/v1/products/" + id + "/versions", null),
                403, "FORBIDDEN");
        assertRefused(send("GET", editor(), "/api/v1/products/" + UUID.randomUUID() + "/versions", null), 404, "PRODUCT_NOT_FOUND");
        send("GET", editor(), "/api/v1/products/" + id + "/versions?size=3&page=1", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(3))
                .andExpect(jsonPath("$.data.totalElements").value(9))
                .andExpect(jsonPath("$.data.items[0].changeType").value("PUBLISHED"));
    }

    // ------------------------------------------------------------------ permissions

    @Test
    @DisplayName("the seeded grants: SALES_MANAGER and SYSTEM_ADMIN hold product-products:DELETE, nobody else does")
    void deletePermissionIsSeededForTwoRoles() {
        List<String> holders = jdbc.queryForList("""
                SELECT r.code FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code = 'product-products:DELETE' ORDER BY r.code""", String.class);
        assertThat(holders).containsExactly("SALES_MANAGER", "SYSTEM_ADMIN");
    }

    @Test
    @DisplayName("only SALES_MANAGER and SYSTEM_ADMIN write products and variants; product-lifecycle is retired"
            + " (01 §2, chốt lại 2026-12-04)")
    void onlyTheManagerAndTheAdminWriteProducts() {
        for (String permission : List.of("product-products:CREATE", "product-products:UPDATE", "product-products:APPROVE",
                "product-variants:CREATE", "product-variants:UPDATE")) {
            assertThat(jdbc.queryForList("""
                    SELECT r.code FROM identity.role_permission rp
                      JOIN identity.app_role r ON r.id = rp.role_id
                      JOIN identity.permission p ON p.id = rp.permission_id
                     WHERE p.code = ? ORDER BY r.code""", String.class, permission))
                    .as(permission).containsExactly("SALES_MANAGER", "SYSTEM_ADMIN");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity.permission WHERE code LIKE 'product-lifecycle:%'",
                Long.class)).isZero();
    }
}
