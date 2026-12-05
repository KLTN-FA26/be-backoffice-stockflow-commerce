package com.stockflow.inventory.internal.service;

import com.stockflow.support.StockedSkus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.inventory.api.ItemLogistics;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.product.internal.service.ProductVariantService.NewVariant;
import com.stockflow.support.Await;
import com.stockflow.support.CartonRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ProductFixtures;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An inventory item read and written by its own id, with no product in the path: the three groups it answers with,
 * the audit row naming the item, the absence of product history, and the refusals the inventory rules own.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class InventoryItemsIntegrationTest {

    @Autowired InventoryItems items;
    @Autowired ProductService products;
    @Autowired com.stockflow.product.api.ProductPublication publication;
    @Autowired ProductVariantService variants;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean CurrentUserProvider users;

    private UUID editor;
    private String suffix;
    private ProductFixtures.Taxonomy tax;

    @BeforeEach
    void setUp() {
        editor = tx.execute(s -> ReferenceRows.user(entityManager));
        suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        tax = ProductFixtures.taxonomy(taxonomy, suffix);
        when(users.current())
                .thenReturn(Optional.of(new CurrentUser(
                        editor, "test-" + editor, Set.of(), Set.of(), DataScope.ALL, Set.of())));
    }

    private record Fixture(UUID productId, String sku, UUID itemId) {}

    /**
     * A product of the catalogue and a customer's SKU on its default variant, with the item the SKU's order made: only
     * a customer's SKU has an item (owner decision Q5, V20270105000100).
     */
    private Fixture fixture() {
        var created = ProductFixtures.draft(products, tax, suffix);
        String sku = ownSkuOf(created.productId(), "FX-" + suffix);
        return new Fixture(created.productId(), sku, itemId(sku));
    }

    /** A customer's SKU drawn on the catalogue variant {@code variantSku}, with its item; its code. */
    private String ownSkuOf(UUID productId, String variantSku) {
        String sku = variantSku + "-C";
        tx.executeWithoutResult(s -> StockedSkus.customerSkuOf(jdbc,
                com.stockflow.support.DemoData.CUSTOMER_ID, productId,
                jdbc.queryForObject("select id from product.variants where sku = ?", UUID.class, variantSku), sku,
                "Item fixture"));
        return sku;
    }

    private UUID itemId(String sku) {
        return jdbc.queryForObject("select id from inventory.inventory_items where sku = ?", UUID.class, sku);
    }

    private ItemLogistics logistics(String unit, String barcode) {
        return new ItemLogistics(unit, barcode);
    }

    private static ErrorCode codeOf(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected a BusinessException");
    }

    @Test
    void getReturnsTheItem() {
        var f = fixture();
        var d = items.get(f.itemId());
        assertThat(d.id()).isEqualTo(f.itemId());
        assertThat(d.sku()).isEqualTo(f.sku());
        assertThat(d.logistics().unitOfMeasure()).isEqualTo("EACH");
    }

    @Test
    void unknownIdIsInventoryItemNotFound() {
        assertThat(codeOf(() -> items.get(UUID.randomUUID()))).isEqualTo(ErrorCode.INVENTORY_ITEM_NOT_FOUND);
    }

    @Test
    void describeBumpsTheVersion() {
        var f = fixture();
        var before = items.get(f.itemId());
        var after = items.describe(f.itemId(), before.version(), logistics("EACH", null));
        assertThat(after.version()).isEqualTo(before.version() + 1);

    }

    @Test
    void writesAuditTheItemIdNotTheVariant() {
        var f = fixture();
        var before = items.get(f.itemId());
        items.describe(f.itemId(), before.version(), logistics("EACH", null));
        Await.until("the audit row of the item", Duration.ofSeconds(10), () -> jdbc.queryForObject(
                "select count(*) from platform.audit_log where resource_type = 'inventory-item' and resource_id = ?",
                Long.class, f.itemId().toString()) > 0);
    }

    @Test
    void writesNoProductHistory() {
        var f = fixture();
        var before = items.get(f.itemId());
        items.describe(f.itemId(), before.version(), logistics("EACH", null));
        assertThat(jdbc.queryForObject("""
                select count(*) from product.product_change_log
                where change_type in ('LOGISTICS','INVENTORY_CONTROL') and product_id = ?""",
                Long.class, f.productId())).isZero();
    }

    @Test
    void editsAreNotRefusedForAPublishedProduct() {
        var f = fixture();
        publication.publish(f.productId());
        var before = items.get(f.itemId());
        var after = items.describe(f.itemId(), before.version(), logistics("EACH", null));
        assertThat(after.version()).isEqualTo(before.version() + 1);
    }

    @Test
    void unitChangeWhileStockIsHeldIs409() {
        var f = fixture();
        // A carton of five in stock: the carton is the stock (ADR-0011).
        tx.executeWithoutResult(s -> CartonRows.carton(jdbc, f.sku(), "HCM-A01-1-A", 5, null, Instant.now(),
                "AVAILABLE"));
        var before = items.get(f.itemId());
        try {
            assertThat(codeOf(() -> items.describe(f.itemId(), before.version(), logistics("BOX", null))))
                    .isEqualTo(ErrorCode.INVENTORY_POLICY_STOCK_CONFLICT);
        } finally {
            tx.executeWithoutResult(s -> {
                jdbc.update("delete from inventory.stock_package where inventory_item_id = ?", f.itemId());
            });
        }
    }

    @Test
    void duplicateBarcodeIs409() {
        var f = fixture();
        var extra = variants.add(f.productId(), new NewVariant("FX-" + suffix + "-16", "16oz", null, null));
        UUID secondId = itemId(ownSkuOf(f.productId(), extra.sku()));
        String barcode = "893" + suffix.replaceAll("[^0-9]", "1");
        var first = items.get(f.itemId());
        items.describe(f.itemId(), first.version(), logistics("EACH", barcode));
        var second = items.get(secondId);
        assertThat(codeOf(() -> items.describe(secondId, second.version(), logistics("EACH", barcode))))
                .isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    void aStaleVersionIsOptimisticLock() {
        var f = fixture();
        var before = items.get(f.itemId());
        items.describe(f.itemId(), before.version(), logistics("EACH", null));
        assertThat(codeOf(() -> items.describe(f.itemId(), before.version(), logistics("EACH", null))))
                .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
    }

}
