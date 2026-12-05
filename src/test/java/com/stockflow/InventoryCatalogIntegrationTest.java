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
    @Autowired com.stockflow.product.api.ProductPublication publication;

    /** 5-3 (kltn-docs 13 BR-04, §4.1 step 2): a variant has no price, so nothing about one keeps a product unlisted. */
    @Test
    void everyVariantIsProjectedWithoutAPrice() {
        var f = fixture();
        gallery(f);
        publishedRaw(f);
        String second = f.sku() + "-2";
        write("insert into product.variants(id,product_id,sku,name,status,attribute_signature,published_at,published_by)"
                + " values (?,?,?,'Second','PUBLISHED','SECOND',now(),'qa')", UUID.randomUUID(), f.product(), second);
        // A DRAFT variant is not published (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới): not projected.
        write("insert into product.variants(id,product_id,sku,name,status,attribute_signature)"
                + " values (?,?,?,'Third','DRAFT','THIRD')", UUID.randomUUID(), f.product(), f.sku() + "-3");
        var source = jdbc.queryForMap("select * from product.products where id=?", f.product());
        projection.project(f.product());
        assertThat(listed(f)).containsExactlyInAnyOrder(f.sku(), second);
        assertThat(jdbc.queryForMap("select * from product.products where id=?", f.product())).isEqualTo(source);
    }

    @Test
    void backfillDoesNotExposeDraftUnpublishedOrUnapprovedMedia() {
        for (boolean unpublished : List.of(false, true)) {
            var f = fixture();
            gallery(f);
            if (unpublished) {
                unpublishedRaw(f);
            }
            projection.project(f.product());
            assertThat(jdbc.queryForObject("select count(*) from catalog.product_listing where product_id=?",
                    Long.class, f.product())).isZero();
        }
        var f = fixture();
        gallery(f);
        publishedRaw(f);
        write("update product.media set is_published=false where variant_id=?", f.skuId());
        // Without a published image no card can be whole: the backfill hides it and settles, not refuses (a refusal
        // would roll the hiding back and leave a stale card listed; 13 Q13, chốt lại 2026-12-04).
        projection.project(f.product());
        assertThat(listed(f)).isEmpty();
        assertThat(projection.needsRepair(f.product())).isFalse();
    }

    @Test
    void rebuildCannotOverwriteANewerEntryAndRollsBackPartialWrites() {
        var f = fixture();
        gallery(f);
        publishedRaw(f);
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

    /**
     * A DRAFT product with a brand, a category and a tax class - all publishing asks for (kltn-docs 01 §5, chốt lại
     * 2026-12-04, vòng đời mới) - and its DRAFT variant.
     */
    Fixture fixture() {
        UUID product = UUID.randomUUID(),
                sku = UUID.randomUUID(),
                category = UUID.randomUUID(),
                brand = UUID.randomUUID();
        String code = ("TEST-" + sku.toString().substring(0, 12)).toUpperCase(Locale.ROOT);
        write(
                "insert into product.categories(id,code,name,slug,path) values (?,?,?,?,?)",
                category,
                code,
                code,
                code.toLowerCase(),
                "/" + code);
        write("insert into product.brands(id,code,name,slug) values (?,?,?,?)", brand, code, code,
                code.toLowerCase(Locale.ROOT));
        write("insert into product.products(id,code,name,tax_class,status,brand_id) values (?,?,?,'STANDARD','DRAFT',?)",
                product, code, "Test paper cup", brand);
        write(
                "insert into product.product_categories(id,product_id,category_id,is_primary)"
                        + " values (?,?,?,true)",
                UUID.randomUUID(),
                product,
                category);
        write(
                "insert into product.variants(id,product_id,sku,name,status,attribute_signature)"
                        + " values (?,?,?,'Standard','DRAFT','')",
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
    }

    /**
     * The product PUBLISHED and its variant with it, written directly (in one transaction: a PUBLISHED variant needs its
     * product PUBLISHED at commit, {@code tg_variants_published_product}).
     */
    void publishedRaw(Fixture f) {
        transactions.executeWithoutResult(s -> {
            jdbc.update("update product.products set status='PUBLISHED',published_at=now() where id=?", f.product());
            jdbc.update("update product.variants set status='PUBLISHED',unpublished_cause=null,published_at=now(),"
                    + "published_by='qa' where id=?", f.skuId());
        });
    }

    /** The product UNPUBLISHED with a reason, its variant taken off with it (cause PRODUCT), written directly. */
    void unpublishedRaw(Fixture f) {
        transactions.executeWithoutResult(s -> {
            jdbc.update("update product.products set status='UNPUBLISHED',unpublished_at=now(),unpublish_reason='QA' "
                    + "where id=?", f.product());
            jdbc.update("update product.variants set status='UNPUBLISHED',unpublished_cause='PRODUCT',published_at=null,"
                    + "published_by=null where id=?", f.skuId());
        });
    }

    /** Published through the modules: the product, then its variant, which needs its own published image. */
    void publishWithVariant(Fixture f) {
        catalog.publish(f.product());
        publication.publishVariant(f.product(), f.skuId());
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
        var a = fixture();
        var b = fixture();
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
        var a = fixture();
        // "the SKU must belong to the product" is gone: the item is addressed by its own id (spec D1)
        touch(a, 0);
        assertThatThrownBy(() -> touch(a, 0)).isInstanceOf(BusinessException.class);
    }

    /**
     * 5-3 (kltn-docs 13 §4.1 step 2): publishing needs the product's brand, never a price, and no approval (kltn-docs
     * 01 §5, chốt lại 2026-12-04, vòng đời mới). A published variant is not asked for (13 Q13): published with none,
     * the storefront shows nothing until one is published.
     */
    @Test
    void aDraftIsPrivateAndPublicationNeedsABrandButNoPublishedVariantOrPrice() {
        var f = fixture();
        projection.project(f.product());
        assertThat(listed(f)).isEmpty();
        UUID brand = jdbc.queryForObject("select brand_id from product.products where id=?", UUID.class, f.product());
        write("update product.products set brand_id=null where id=?", f.product());
        assertThatThrownBy(() -> catalog.publish(f.product()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRODUCT_BRAND_REQUIRED));
        write("update product.products set brand_id=? where id=?", brand, f.product());
        assertThat(catalog.publish(f.product())).as("a DRAFT variant is not one left unpublished").isEmpty();
        projection.project(f.product());
        assertThat(listed(f)).as("published, no variant published: no card").isEmpty();
        gallery(f);
        publication.publishVariant(f.product(), f.skuId());
        projection.project(f.product());
        assertThat(listed(f)).containsExactly(f.sku());
    }

    @Test
    void publishProjectsAllSkusAndUnpublishHidesImmediatelyEvenBeforeProjection() {
        var f = fixture();
        gallery(f);
        publishWithVariant(f);
        projection.project(f.product());
        assertThat(listed(f)).hasSize(1);
        catalog.unpublish(f.product(), "QA");
        assertThat(listed(f)).isEmpty();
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
    void negativeVersionIsHttp400AndPublicCatalogReturnsAPage() throws Exception {
        var f = fixture();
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
    void duplicatePublicationDoesNotIncrementRevision() {
        var f = fixture();
        gallery(f);
        publishWithVariant(f);
        long revision = revisionOf(f);
        catalog.publish(f.product());
        assertThat(revisionOf(f)).isEqualTo(revision);
        projection.project(f.product());
        projection.project(f.product());
        assertThat(
                        jdbc.queryForObject(
                                "select count(*) from catalog.catalog_entry where product_id=?",
                                Integer.class,
                                f.product()))
                .isEqualTo(1);
    }

    @Test
    void twoWritersWithTheSameSkuVersionCannotBothWin() throws Exception {
        var f = fixture();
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

    /**
     * The catalogue variant has no inventory item (V20270105000100); the customer's SKU drawn on it has one once
     * ordered, versioned on its own: describing it moves its version, not the variant's.
     */
    @Test
    void anOrderedCustomerSkusItemHasItsOwnVersionAndTheVariantNone() {
        var f = fixture();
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
    void aVariantsPublicationNeedsItsOwnPublishedImageAndAnUnpublishedVariantCannotBePurchased() {
        var f = fixture();
        gallery(f);
        write("update product.media set is_published=false where variant_id=?", f.skuId());
        catalog.publish(f.product());
        assertThatThrownBy(() -> publication.publishVariant(f.product(), f.skuId()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e ->
                                assertThat(e.errorCode())
                                        .isEqualTo(ErrorCode.PRODUCT_GALLERY_REQUIRED));
        // An image its own uploader published counts: no second person since ADR-0012.
        write(
                "update product.media set is_published=true, created_by=published_by::text where variant_id=?",
                f.skuId());
        publication.publishVariant(f.product(), f.skuId());
        projection.project(f.product());
        publication.unpublishVariant(f.product(), f.skuId());
        assertThat(productService.purchasability(Set.of(f.sku())))
                .containsEntry(f.sku().toUpperCase(), com.stockflow.product.api.Purchasability.VARIANT_NOT_PUBLISHED);
    }

    @Test
    void canonicalGalleryUrlReadsOnlyApprovedImagesAndHidesImmediately() throws Exception {
        var f = fixture();
        gallery(f);
        write(
                "insert into product.media(id,variant_id,url) values"
                        + " (?,?,'https://example.test/private.jpg')",
                UUID.randomUUID(),
                f.skuId());
        publishWithVariant(f);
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
        catalog.unpublish(f.product(), "QA");
        mvc.perform(MockMvcRequestBuilders.get(path + "/gallery"))
                .andExpect(MockMvcResultMatchers.status().isNotFound());
    }

    /** The SKUs of the product on the storefront now: its published catalogue entries. */
    private List<String> listed(Fixture f) {
        return jdbc.queryForList("select sku from catalog.catalog_entry where product_id=? and published", String.class,
                f.product());
    }

    private long revisionOf(Fixture f) {
        return jdbc.queryForObject("select revision from catalog.product_listing where product_id=?", Long.class,
                f.product());
    }
}
