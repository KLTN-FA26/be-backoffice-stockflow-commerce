package com.stockflow;

import static org.assertj.core.api.Assertions.*;

import com.stockflow.catalog.internal.service.CatalogCommerceService;
import com.stockflow.catalog.internal.service.CatalogProjectionService;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.inventory.api.*;
import com.stockflow.inventory.internal.service.InventoryItems;
import com.stockflow.order.api.OrderService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@IntegrationTest
@Import(PostgresContainer.class)
@AutoConfigureMockMvc
class InventoryCatalogIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryItems items;
    @Autowired InventoryControlService inventoryControl;
    @Autowired InventoryService inventory;
    @Autowired CatalogCommerceService catalog;
    @Autowired CatalogProjectionService projection;
    @Autowired com.stockflow.catalog.internal.service.CatalogProjectionListener projectionListener;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc mvc;
    @Autowired OrderService orders;
    @Autowired com.stockflow.product.api.ProductService productService;

    /** 5-3 (kltn-docs 13 BR-04, §4.1 step 2): a variant has no price, so nothing about one keeps a product unlisted. */
    @Test
    void everyVariantIsProjectedWithoutAPrice() {
        var f = fixture("APPROVED");
        gallery(f);
        String second = f.sku() + "-2";
        write("insert into product.variants(id,product_id,sku,name,status,attribute_signature,published_at,published_by)"
                + " values (?,?,?,'Second','ACTIVE','SECOND',now(),'qa')", UUID.randomUUID(), f.product(), second);
        // ACTIVE but not marked for the storefront (kltn-docs 13 BR-19): not projected.
        write("insert into product.variants(id,product_id,sku,name,status,attribute_signature)"
                + " values (?,?,?,'Third','ACTIVE','THIRD')", UUID.randomUUID(), f.product(), f.sku() + "-3");
        write("update product.products set status='PUBLISHED',published_at=now() where id=?", f.product());
        var source = jdbc.queryForMap("select * from product.products where id=?", f.product());
        projection.project(f.product());
        assertThat(catalog.detail(catalog.get(f.product()).slug()).page().variants())
                .extracting(com.stockflow.product.api.StorefrontProduct.Variant::sku).containsExactlyInAnyOrder(f.sku(), second);
        assertThat(jdbc.queryForMap("select * from product.products where id=?", f.product())).isEqualTo(source);
    }

    @Test
    void backfillDoesNotExposeDraftApprovedOrUnapprovedMedia() {
        for (String status : List.of("DRAFT", "APPROVED")) {
            var f = fixture(status);
            gallery(f);
            projection.project(f.product());
            assertThat(jdbc.queryForObject("select count(*) from catalog.product_listing where product_id=?",
                    Long.class, f.product())).isZero();
        }
        var f = fixture("APPROVED");
        gallery(f);
        write("update product.products set status='PUBLISHED',published_at=now() where id=?", f.product());
        write("update product.media set is_published=false where variant_id=?", f.skuId());
        assertThatThrownBy(() -> projection.project(f.product()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRODUCT_GALLERY_REQUIRED));
        assertThat(jdbc.queryForObject("select count(*) from catalog.product_listing where product_id=?",
                Long.class, f.product())).isZero();
    }

    @Test
    void rebuildCannotOverwriteANewerEntryAndRollsBackPartialWrites() {
        var f = fixture("APPROVED");
        gallery(f);
        write("update product.products set status='PUBLISHED',published_at=now() where id=?", f.product());
        projection.project(f.product());
        write("update catalog.catalog_entry set source_revision=100,title='Newer snapshot' where sku=?", f.sku());
        var entry = jdbc.queryForMap("select * from catalog.catalog_entry where sku=?", f.sku());
        assertThatThrownBy(() -> projection.project(f.product()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(jdbc.queryForMap("select * from catalog.catalog_entry where sku=?", f.sku())).isEqualTo(entry);
    }

    /**
     * A catalogue product and its variant ({@code sku}, what the catalog lists), and a customer's SKU drawn on it
     * ({@code stockSku}) with the inventory item an order of it made (owner decisions Q4, Q5, V20270105000100): a
     * catalogue variant has no item and holds no stock, so what is stocked and described is the customer's SKU.
     */
    record Fixture(UUID product, UUID skuId, String sku, String stockSku, UUID itemId) {}

    int write(String sql, Object... args) {
        return transactions.execute(status -> jdbc.update(sql, args));
    }

    Fixture fixture(String status) {
        UUID product = UUID.randomUUID(),
                sku = UUID.randomUUID(),
                category = UUID.randomUUID();
        String code = ("TEST-" + sku.toString().substring(0, 12)).toUpperCase(Locale.ROOT);
        write(
                "insert into product.categories(id,code,name,slug,path) values (?,?,?,?,?)",
                category,
                code,
                code,
                code.toLowerCase(),
                "/" + code);
        write(
                """
insert into product.products(id,code,name,tax_class,slug,status,submitted_by,submitted_at,approved_by,approved_at,discontinued_at,
                             discontinue_reason)
values (?,?,?,'STANDARD',?,?,md5('demo:user:editor')::uuid,now(),
        md5('demo:user:approver')::uuid,now(),case when ?='DISCONTINUED' then now() end,
        case when ?='DISCONTINUED' then 'test fixture' end)
""",
                product,
                code,
                "Test paper cup",
                code.toLowerCase(),
                status,
                status,
                status);
        write(
                "insert into product.product_categories(id,product_id,category_id,is_primary)"
                        + " values (?,?,?,true)",
                UUID.randomUUID(),
                product,
                category);
        write(
                "insert into product.variants(id,product_id,sku,name,status,attribute_signature)"
                        + " values (?,?,?,'Standard','ACTIVE','')",
                sku,
                product,
                code);
        String stockSku = com.stockflow.support.CustomerSkuRows.issueOn(jdbc, transactions,
                com.stockflow.support.DemoData.CUSTOMER_ID,
                new com.stockflow.support.ReferenceRows.ProductRow(product, sku, code), 2).sku();
        UUID itemId = transactions.execute(s -> com.stockflow.support.CartonRows.item(jdbc, stockSku));
        return new Fixture(product, sku, code, stockSku, itemId);
    }

    void gallery(Fixture f) {
        write(
                """
insert into product.media(id,variant_id,url,is_published,published_at,published_by,created_by)
values (?,?,'https://example.test/cover.jpg',true,now(),md5('demo:user:approver')::uuid,
        md5('demo:user:editor')::uuid::text)
""",
                UUID.randomUUID(),
                f.skuId());
        // With its own image the variant is marked for the storefront (kltn-docs 13 BR-19): the product may go up.
        write("update product.variants set published_at=now(), published_by='qa' where id=?", f.skuId());
    }

    /** One sealed carton of 2 units at HCM-A01-1-A; its id. */
    UUID carton(Fixture f, Instant receipt) {
        // In a transaction: the pool does not auto-commit.
        return transactions.execute(status -> com.stockflow.support.CartonRows.stock(jdbc, f.stockSku(), "HCM-A01-1-A", 1,
                2, null, receipt)).getFirst().id();
    }

    /** Describes the item with the logistics it already has: a write that advances the version and nothing else. */
    InventoryItems.Detail touch(Fixture f, long expectedVersion) {
        return items.describe(f.itemId(), expectedVersion, items.get(f.itemId()).logistics());
    }

    @Test
    void batchAvailabilityExcludesHoldsAndBlockedStock() {
        var a = fixture("DRAFT");
        var b = fixture("DRAFT");
        Instant received = Instant.parse("2026-01-02T00:00:00Z");
        // Since team plan 4C-2 only whole sealed cartons nothing holds are promised: two free cartons of 2 count; a
        // held one - a live allocation names it (ADR-0011) - and cartons not AVAILABLE do not.
        transactions.executeWithoutResult(s -> {
            com.stockflow.support.CartonRows.stock(jdbc, a.stockSku(), "HCM-A01-1-A", 2, 2, null, received);
            UUID held = com.stockflow.support.CartonRows.stock(jdbc, a.stockSku(), "HCM-A01-1-A", 1, 2, null, received)
                    .getFirst().id();
            // Held for an order: one HELD allocation naming the carton is what "taken" is. Any order of the demo will do.
            jdbc.update("""
                    insert into inventory.stock_reservation (id, stock_package_id, order_id, root_request_id, request_id,
                                                             reserved_at, status, sku, cartons, units_per_carton)
                    select ?, ?, (select id from ordering.customer_order order by id limit 1), ?, ?, now(), 'HELD', ?, 1, 2
                    """, UUID.randomUUID(), held, UUID.randomUUID(), UUID.randomUUID(), a.stockSku());
            for (String status : List.of("INBOUND", "BLOCKED")) {
                com.stockflow.support.CartonRows.stock(jdbc, a.stockSku(), "HCM-A01-1-A", 1, 2, null, received, status);
            }
            com.stockflow.support.CartonRows.stock(jdbc, b.stockSku(), "HCM-A01-1-A", 1, 2, null, received, "QUARANTINE");
        });
        var available = inventory.availableQuantities(Set.of(a.stockSku(), b.stockSku(), "MISSING-SKU"));
        assertThat(available.get(a.stockSku())).isEqualTo(4L);
        assertThat(available.getOrDefault(b.stockSku(), 0L)).isZero();
        assertThat(available.getOrDefault("MISSING-SKU", 0L)).isZero();
    }

    @Test
    void staleVersionCannotOverwrite() {
        var a = fixture("DRAFT");
        // "the SKU must belong to the product" is gone: the item is addressed by its own id (spec D1)
        touch(a, 0);
        assertThatThrownBy(() -> touch(a, 0)).isInstanceOf(BusinessException.class);
    }

    /** 5-3 (kltn-docs 13 §4.1 step 2): publishing needs an approved product and gallery, never a price. */
    @Test
    void draftSeoIsPrivateAndPublicationRequiresAnApprovedGalleryButNoPrice() {
        var f = fixture("DRAFT");
        catalog.edit(f.product(), 0, "draft-" + f.sku(), "Private SEO", null);
        projection.project(f.product());
        assertThatThrownBy(() -> catalog.detail("draft-" + f.sku().toLowerCase()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> catalog.publish(f.product()))
                .isInstanceOf(BusinessException.class);
        write("update product.products set status='APPROVED' where id=?", f.product());
        assertThatThrownBy(() -> catalog.publish(f.product()))
                .isInstanceOf(BusinessException.class);
        gallery(f);
        catalog.publish(f.product());
        projection.project(f.product());
        assertThat(catalog.detail("draft-" + f.sku().toLowerCase()).page().variants())
                .extracting(com.stockflow.product.api.StorefrontProduct.Variant::sku).containsExactly(f.sku());
    }

    @Test
    void publishProjectsAllSkusAndUnpublishHidesImmediatelyEvenBeforeProjection() {
        var f = fixture("APPROVED");
        gallery(f);
        catalog.edit(f.product(), 0, "public-" + f.sku(), "SEO", null);
        catalog.publish(f.product());
        projection.project(f.product());
        String slug = catalog.get(f.product()).slug();
        assertThat(catalog.detail(slug).page().variants()).hasSize(1);
        catalog.unpublish(f.product());
        assertThatThrownBy(() -> catalog.detail(slug)).isInstanceOf(BusinessException.class);
        projection.project(f.product()); // A late event must not resurrect the product.
        assertThat(
                        jdbc.queryForObject(
                                "select count(*) from catalog.catalog_entry where product_id=? and"
                                        + " published",
                                Integer.class,
                                f.product()))
                .isZero();
    }

    @Test
    void duplicateNormalizedSlugIsConflictAndPublishedSlugCannotChange() {
        var a = fixture("DRAFT");
        var b = fixture("DRAFT");
        String slug = "unique-" + a.sku();
        catalog.edit(a.product(), 0, slug, null, null);
        assertThatThrownBy(() -> catalog.edit(b.product(), 0, slug.toLowerCase(), null, null))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CATALOG_SLUG_EXISTS));
    }

    @Test
    void negativeVersionIsHttp400AndPublicCatalogReturnsAPage() throws Exception {
        var f = fixture("DRAFT");
        mvc.perform(
                        MockMvcRequestBuilders.put("/api/v1/inventory/items/" + f.itemId() + "/logistics")
                                .contentType("application/json")
                                .content(
                                        """
{"version":-1,"unitOfMeasure":"EACH","storageClass":"NORMAL","requiresAdultSignature":false}
"""))
                .andExpect(MockMvcResultMatchers.status().isBadRequest());
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/catalog/variants"))
                .andExpect(MockMvcResultMatchers.status().isOk());
    }

    // inventoryControlCannotChangeDuringApprovalOrAfterDiscontinuation removed: an inventory item is
    // independent of its product's status (spec D1); the policy is editable in every product state.

    @Test
    void duplicatePublicationDoesNotIncrementRevisionAndOlderEventUsesLatestSeo() {
        var f = fixture("APPROVED");
        gallery(f);
        catalog.edit(f.product(), 0, "repeat-" + f.sku(), "Old SEO", null);
        catalog.publish(f.product());
        long revision = catalog.get(f.product()).revision();
        catalog.publish(f.product());
        assertThat(catalog.get(f.product()).revision()).isEqualTo(revision);
        catalog.edit(f.product(), revision, catalog.get(f.product()).slug(), "New SEO", null);
        projection.project(f.product());
        projection.project(f.product());
        assertThat(catalog.detail(catalog.get(f.product()).slug()).seoTitle()).isEqualTo("New SEO");
        assertThat(
                        jdbc.queryForObject(
                                "select count(*) from catalog.catalog_entry where product_id=?",
                                Integer.class,
                                f.product()))
                .isEqualTo(1);
    }

    @Test
    void twoWritersWithTheSameSkuVersionCannotBothWin() throws Exception {
        var f = fixture("DRAFT");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            Callable<Boolean> action =
                    () -> {
                        start.await();
                        try {
                            touch(f, 0);
                            return true;
                        } catch (BusinessException e) {
                            assertThat(e.errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
                            return false;
                        }
                    };
            var first = executor.submit(action);
            var second = executor.submit(action);
            start.countDown();
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void simultaneousSlugClaimHasOneWinnerAndOneBusinessConflict() throws Exception {
        var a = fixture("DRAFT");
        var b = fixture("DRAFT");
        String slug = "race-" + a.sku();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var futures =
                    List.of(a, b).stream()
                            .map(
                                    f ->
                                            executor.submit(
                                                    () -> {
                                                        start.await();
                                                        try {
                                                            catalog.edit(
                                                                    f.product(),
                                                                    0,
                                                                    slug,
                                                                    null,
                                                                    null);
                                                            return true;
                                                        } catch (BusinessException e) {
                                                            assertThat(e.errorCode())
                                                                    .isEqualTo(
                                                                            ErrorCode
                                                                                    .CATALOG_SLUG_EXISTS);
                                                            return false;
                                                        }
                                                    }))
                            .toList();
            start.countDown();
            assertThat(
                            List.of(
                                    futures.get(0).get(15, TimeUnit.SECONDS),
                                    futures.get(1).get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    /**
     * The catalogue variant has no inventory item (V20270105000100); the customer's SKU drawn on it has one once
     * ordered, versioned on its own: describing it moves its version, not the variant's.
     */
    @Test
    void anOrderedCustomerSkusItemHasItsOwnVersionAndTheVariantNone() {
        var f = fixture("DRAFT");
        write("update product.variants set status='DRAFT' where id=?", f.skuId());
        assertThat(inventory.itemIdsOf(List.of(f.sku()))).isEmpty();
        var initial = items.get(f.itemId());
        var saved = touch(f, initial.version());
        assertThat(saved.version()).isEqualTo(initial.version() + 1);
        assertThat(
                        jdbc.queryForObject(
                                "select version from product.variants where id=?",
                                Long.class,
                                f.skuId()))
                .isZero();
        assertThat(
                        jdbc.queryForObject(
                                "select to_regclass('inventory.sku_policy')::text", String.class))
                .isNull();
    }

    @Test
    void seoReadsCanonicalSourceAndProjectionRefreshesAfterDirectSourceEdit() {
        var f = fixture("APPROVED");
        gallery(f);
        var listing = catalog.edit(f.product(), 0, "source-" + f.sku(), "First", "d".repeat(600));
        assertThat(
                        jdbc.queryForObject(
                                "select seo_title from product.products where id=?",
                                String.class,
                                f.product()))
                .isEqualTo("First");
        catalog.publish(f.product());
        projection.project(f.product());
        long staleRevision = catalog.get(f.product()).revision();
        write(
                "update product.products set seo_title='Canonical edit',version=version+1 where"
                        + " id=?",
                f.product());
        assertThat(catalog.get(f.product()).seoTitle()).isEqualTo("Canonical edit");
        assertThatThrownBy(
                        () ->
                                catalog.edit(
                                        f.product(),
                                        staleRevision,
                                        listing.slug(),
                                        "Stale edit",
                                        null))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        projection.project(f.product());
        assertThat(catalog.detail(listing.slug()).seoTitle()).isEqualTo("Canonical edit");
        assertThat(catalog.detail(listing.slug()).seoDescription()).hasSize(600);
        catalog.unpublish(f.product());
        assertThatThrownBy(
                        () ->
                                catalog.edit(
                                        f.product(),
                                        catalog.get(f.product()).revision(),
                                        "changed-" + f.sku(),
                                        null,
                                        null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () ->
                                write(
                                        "update product.products set slug=? where id=?",
                                        "changed-" + f.sku().toLowerCase(),
                                        f.product()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void publicationNeedsAPublishedImageAndBlockedVariantsCannotBePurchased() {
        var f = fixture("APPROVED");
        gallery(f);
        write("update product.media set is_published=false where variant_id=?", f.skuId());
        catalog.edit(f.product(), 0, "media-" + f.sku(), null, null);
        assertThatThrownBy(() -> catalog.publish(f.product()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e ->
                                assertThat(e.errorCode())
                                        .isEqualTo(ErrorCode.PRODUCT_GALLERY_REQUIRED));
        // An image its own uploader published counts: no second person since ADR-0012.
        write(
                "update product.media set is_published=true, created_by=published_by::text where variant_id=?",
                f.skuId());
        catalog.publish(f.product());
        projection.project(f.product());
        write("update product.variants set status='BLOCKED' where id=?", f.skuId());
        assertThat(productService.purchasability(Set.of(f.sku())))
                .containsEntry(f.sku().toUpperCase(), com.stockflow.product.api.Purchasability.VARIANT_NOT_ACTIVE);
    }

    @Test
    void canonicalGalleryUrlReadsOnlyApprovedImagesAndHidesImmediately() throws Exception {
        var f = fixture("APPROVED");
        gallery(f);
        write(
                "insert into product.media(id,variant_id,url) values"
                        + " (?,?,'https://example.test/private.jpg')",
                UUID.randomUUID(),
                f.skuId());
        catalog.publish(f.product());
        projection.project(f.product());
        // The storefront page is the variant's (kltn-docs 13 chốt lại 2026-12-02).
        String path = "/api/v1/catalog/variants/"
                + jdbc.queryForObject("select slug from product.variants where id=?", String.class, f.skuId());
        mvc.perform(MockMvcRequestBuilders.get(path))
                .andExpect(
                        MockMvcResultMatchers.jsonPath("$.data.galleryUrl")
                                .value(path + "/gallery"));
        mvc.perform(MockMvcRequestBuilders.get(path + "/gallery"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.data.images.length()").value(1))
                .andExpect(
                        MockMvcResultMatchers.jsonPath("$.data.images[0].url")
                                .value("https://example.test/cover.jpg"));
        catalog.unpublish(f.product());
        mvc.perform(MockMvcRequestBuilders.get(path + "/gallery"))
                .andExpect(MockMvcResultMatchers.status().isNotFound());
    }
}
