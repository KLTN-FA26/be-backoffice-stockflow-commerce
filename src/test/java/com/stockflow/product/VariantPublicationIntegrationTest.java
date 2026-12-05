package com.stockflow.product;

import com.stockflow.catalog.internal.service.CatalogCommerceService;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.api.VariantCommerce;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.product.internal.service.ProductTaxonomyService.CategoryDetails;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.product.internal.service.ProductVariantService.NewVariant;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * A catalogue variant's own slug, SEO and storefront marking (kltn-docs 13 BR-09, BR-18, BR-19; owner decisions
 * Q13-Q17 of 2026-12-02), through the catalogue service the back office calls. Nothing the storefront shows changes
 * yet: these are the variant's own columns and their rules.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class VariantPublicationIntegrationTest {

    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired CatalogCommerceService catalog;
    @Autowired com.stockflow.catalog.internal.service.CatalogVariantService storefront;
    @Autowired com.stockflow.catalog.internal.service.CatalogProjectionService projection;
    @Autowired com.stockflow.product.api.ProductPublication publication;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean CurrentUserProvider users;

    UUID editor;
    String suffix;
    ProductSummary cup;
    UUID extra;

    @BeforeEach
    void cup() {
        editor = tx.execute(s -> ReferenceRows.user(entityManager));
        when(users.current()).thenReturn(Optional.of(new CurrentUser(editor, "test-" + editor, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID brand = taxonomy.createBrand("BR-" + suffix, "Brand " + suffix, null).id();
        UUID category = taxonomy.createCategory("CAT-" + suffix, null,
                new CategoryDetails("Ly", 0, null, null, null, true)).id();
        cup = products.create(new CreateProductCommand("LG-" + suffix, "Ly giấy " + suffix, brand, category,
                "Ly in logo", null, TaxClass.STANDARD, List.of()));
        extra = variants.add(cup.productId(), new NewVariant("LG-" + suffix + ".16", "Ly 16oz", null, null)).id();
    }

    private void approve() {
        products.submit(cup.productId(), editor);
        products.approve(cup.productId(), tx.execute(s -> ReferenceRows.user(entityManager)));
    }

    /** A published image of the variant's own, written as the upload flow leaves it (in a transaction: no autocommit). */
    private void publishedImageOf(UUID variantId) {
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.media (id, variant_id, kind, url, is_published, "
                + "published_at, published_by, created_by) VALUES (?, ?, 'IMAGE', 'https://cdn.example.test/x.png', "
                + "true, now(), ?, 'qa')", UUID.randomUUID(), variantId, editor));
    }

    private VariantCommerce read() {
        return catalog.variant(cup.productId(), extra);
    }

    private static void refused(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
    }

    @Test
    @DisplayName("a new variant's slug is its SKU folded like a product's code; a second one folding the same gets a suffix")
    void slugFromSku() {
        assertThat(read().slug()).isEqualTo("lg-" + suffix.toLowerCase() + "-16");
        UUID twin = variants.add(cup.productId(), new NewVariant("LG-" + suffix + "-16", "Ly 16oz B", null, null)).id();
        String twinSlug = catalog.variant(cup.productId(), twin).slug();
        assertThat(twinSlug).startsWith("lg-" + suffix.toLowerCase() + "-16-").hasSize(read().slug().length() + 9);
    }

    @Test
    @DisplayName("marking needs a published product (13 chốt lại 2026-12-04), an ACTIVE variant and a published image"
            + " of its own - no template")
    void markingChecklist() {
        refused(() -> catalog.publishVariant(cup.productId(), extra), ErrorCode.PRODUCT_NOT_PUBLISHED);
        approve();
        refused(() -> catalog.publishVariant(cup.productId(), extra), ErrorCode.PRODUCT_NOT_PUBLISHED);
        catalog.publish(cup.productId());
        refused(() -> catalog.publishVariant(cup.productId(), extra), ErrorCode.PRODUCT_GALLERY_REQUIRED);
        publishedImageOf(extra);

        VariantCommerce marked = catalog.publishVariant(cup.productId(), extra);
        assertThat(marked.publishedAt()).isNotNull();
        assertThat(marked.publishedBy()).as("the marker's user id, as a product's publisher").isEqualTo(editor.toString());
        assertThat(marked.productStatus().name()).isEqualTo("PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT first_published_at IS NOT NULL FROM product.variants WHERE id = ?",
                Boolean.class, extra)).as("the trigger stamps the first marking").isTrue();

        assertThat(catalog.unpublishVariant(cup.productId(), extra).publishedAt()).isNull();
        assertThat(read().firstPublishedAt()).as("unmarking keeps the first marking").isNotNull();
        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("slug and SEO: edited at the version read, unique, and frozen once the variant has been on the storefront")
    void editingCommerce() {
        VariantCommerce before = read();
        VariantCommerce edited = catalog.editVariant(cup.productId(), extra, before.version(), "Ly Giấy 16 Oz",
                "Ly giấy 16oz in logo", "Mô tả SEO");
        assertThat(edited.slug()).as("normalised like a product's slug").isEqualTo("ly-giay-16-oz");
        assertThat(edited.seoTitle()).isEqualTo("Ly giấy 16oz in logo");
        refused(() -> catalog.editVariant(cup.productId(), extra, before.version(), "other", null, null),
                ErrorCode.OPTIMISTIC_LOCK);

        String defaultSlug = jdbc.queryForObject("SELECT slug FROM product.variants WHERE product_id = ? AND is_default",
                String.class, cup.productId());
        refused(() -> catalog.editVariant(cup.productId(), extra, read().version(), defaultSlug, null, null),
                ErrorCode.CATALOG_SLUG_EXISTS);

        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        catalog.unpublishVariant(cup.productId(), extra);
        refused(() -> catalog.editVariant(cup.productId(), extra, read().version(), "ly-moi", null, null),
                ErrorCode.CONFLICT);
        assertThat(catalog.editVariant(cup.productId(), extra, read().version(), "ly-giay-16-oz", "SEO mới", null)
                .seoTitle()).as("the SEO still changes, the slug does not").isEqualTo("SEO mới");
        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("an obsolete variant leaves the storefront for good: its marking goes with it")
    void obsoleteUnmarks() {
        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        variants.obsolete(cup.productId(), extra);
        assertThat(read().publishedAt()).isNull();
        refused(() -> catalog.publishVariant(cup.productId(), extra), ErrorCode.INVALID_VARIANT_TRANSITION);
        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("the storefront shows only the marked variants (BR-19)")
    void storefrontShowsOnlyMarkedVariants() {
        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);

        assertThat(publication.read(cup.productId()).skus())
                .extracting(com.stockflow.product.api.PublicationProduct.PublicationSku::sku)
                .containsExactly("LG-" + suffix + ".16");
        assertThat(publication.storefront(cup.productId()).variants())
                .extracting(com.stockflow.product.api.StorefrontProduct.Variant::sku)
                .as("the default variant is ACTIVE but not marked").containsExactly("LG-" + suffix + ".16");

        projection.project(cup.productId());
        assertThat(jdbc.queryForMap("SELECT id, slug, title, published FROM catalog.catalog_entry WHERE sku = ?",
                "LG-" + suffix + ".16"))
                .as("the entry is the variant's own page: its id, its slug, product · variant")
                .containsEntry("id", extra)
                .containsEntry("slug", read().slug())
                .containsEntry("title", "Ly giấy " + suffix + " · Ly 16oz")
                .containsEntry("published", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.catalog_entry WHERE product_id = ? AND published",
                Long.class, cup.productId())).as("the unmarked default variant has no visible entry").isEqualTo(1L);

        Object version = jdbc.queryForObject("SELECT version FROM catalog.catalog_entry WHERE id = ?", Long.class, extra);
        projection.project(cup.productId());
        assertThat(jdbc.queryForObject("SELECT version FROM catalog.catalog_entry WHERE id = ?", Long.class, extra))
                .as("nothing moved: the projection writes nothing").isEqualTo(version);
        catalog.editVariant(cup.productId(), extra, read().version(), read().slug(), "Ly 16oz in logo", null);
        projection.project(cup.productId());
        assertThat(jdbc.queryForObject("SELECT seo_title FROM catalog.catalog_entry WHERE id = ?", String.class, extra))
                .as("the variant's SEO alone moved: its entry follows").isEqualTo("Ly 16oz in logo");

        catalog.unpublishVariant(cup.productId(), extra);
        assertThat(publication.storefront(cup.productId()).variants()).isEmpty();
    }

    @Test
    @DisplayName("a product publishes without its own storefront content ever being saved (13 chốt lại 2026-12-02, Q2)")
    void publishesWithoutTheProductsOwnListing() {
        approve();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.product_listing WHERE product_id = ?",
                Long.class, cup.productId())).as("nothing of the product was saved for the storefront").isZero();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        projection.project(cup.productId());

        assertThat(jdbc.queryForObject("SELECT status FROM product.products WHERE id = ?", String.class,
                cup.productId())).isEqualTo("PUBLISHED");
        assertThat(storefront.detail(read().slug()).entry().variantId()).as("its marked variant is on the storefront")
                .isEqualTo(extra);

        // Off the storefront again: the database is shared, and the other tests search it.
        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("the storefront by variant: a card and a page per marked variant, siblings to switch to, gone when unmarked")
    void storefrontByVariant() {
        approve();
        catalog.publish(cup.productId());
        UUID first = jdbc.queryForObject("SELECT id FROM product.variants WHERE product_id = ? AND is_default",
                UUID.class, cup.productId());
        publishedImageOf(first);
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), first);
        catalog.publishVariant(cup.productId(), extra);
        projection.project(cup.productId());

        var byName = storefront.search("ly giay " + suffix.toLowerCase(), null, null, 0, 20).items();
        assertThat(byName).extracting(c -> c.sku()).containsExactlyInAnyOrder("LG-" + suffix, "LG-" + suffix + ".16");
        assertThat(byName).allSatisfy(c -> assertThat(c.primaryImageUrl()).isNotNull());
        assertThat(storefront.search("lg-" + suffix.toLowerCase() + ".1", null, null, 0, 20).items())
                .as("a SKU prefix finds the variant").extracting(c -> c.sku()).contains("LG-" + suffix + ".16");

        String slug = read().slug();
        var page = storefront.detail(slug);
        assertThat(page.entry().variantId()).isEqualTo(extra);
        assertThat(page.productName()).isEqualTo("Ly giấy " + suffix);
        assertThat(page.siblings()).extracting(s -> s.entry().sku())
                .containsExactly("LG-" + suffix, "LG-" + suffix + ".16");
        assertThat(storefront.gallery(slug)).allSatisfy(i -> assertThat(i.variantId()).isEqualTo(extra));
        assertThat(storefront.customization(slug).templates()).as("no template: shown all the same (Q14)").isEmpty();

        assertThat(storefront.designable(null, cup.productId(), 0, 20).items())
                .as("no variant of it has a template: no group to design on (12 BR-02)").isEmpty();

        catalog.unpublishVariant(cup.productId(), extra);
        projection.project(cup.productId());
        refused(() -> storefront.detail(slug), ErrorCode.NOT_FOUND);
        assertThat(storefront.search("ly giay " + suffix.toLowerCase(), null, null, 0, 20).items())
                .extracting(c -> c.sku()).containsExactly("LG-" + suffix);

        // 13 Q8: the slug taken off still finds its product's variants on the storefront, itself excluded.
        assertThat(storefront.alternatives(slug)).extracting(c -> c.sku()).containsExactly("LG-" + suffix);
        String firstSlug = storefront.alternatives(slug).getFirst().slug();
        assertThat(storefront.alternatives(firstSlug)).as("the one on the storefront is not its own alternative")
                .isEmpty();
        assertThat(storefront.alternatives("khong-co-slug-nay")).as("an unknown slug: no suggestion, no error")
                .isEmpty();
        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
        assertThat(storefront.alternatives(slug)).as("the product off the storefront: nothing to suggest").isEmpty();
    }

    private List<String> listed() {
        return storefront.search("ly giay " + suffix.toLowerCase(), null, null, 0, 20).items().stream()
                .map(c -> c.sku()).toList();
    }

    @Test
    @DisplayName("the product goes up first: published with nothing marked it shows nothing, a variant marked afterwards"
            + " goes up at once (13 Q13, chốt lại 2026-12-04)")
    void publishBeforeMarking() {
        approve();
        catalog.publish(cup.productId());
        projection.project(cup.productId());
        assertThat(jdbc.queryForObject("SELECT status FROM product.products WHERE id = ?", String.class,
                cup.productId())).isEqualTo("PUBLISHED");
        assertThat(listed()).as("nothing marked: no card").isEmpty();
        assertThat(projection.needsRepair(cup.productId())).as("an empty storefront is a settled projection").isFalse();

        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        projection.project(cup.productId());
        assertThat(listed()).containsExactly("LG-" + suffix + ".16");

        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    private long productVersion() {
        return jdbc.queryForObject("SELECT version FROM product.products WHERE id = ?", Long.class, cup.productId());
    }

    private boolean marked() {
        return jdbc.queryForObject("SELECT published_at IS NOT NULL FROM product.variants WHERE id = ?", Boolean.class,
                extra);
    }

    @Test
    @DisplayName("a product taken off the storefront unmarks its variants: marking again needs it published again"
            + " (13 BR-19, chốt lại 2026-12-04)")
    void unpublishingTheProductUnmarksItsVariants() {
        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        assertThat(marked()).isTrue();

        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
        assertThat(marked()).as("unpublished: no variant stays marked").isFalse();
        assertThat(read().firstPublishedAt()).as("the slug stays frozen").isNotNull();
        refused(() -> catalog.publishVariant(cup.productId(), extra), ErrorCode.PRODUCT_NOT_PUBLISHED);

        catalog.publish(cup.productId());
        assertThat(marked()).as("publishing the product again marks nothing by itself").isFalse();
        catalog.publishVariant(cup.productId(), extra);
        assertThat(marked()).isTrue();

        products.suspend(cup.productId(), "Tạm ngừng bán", productVersion());
        assertThat(marked()).as("suspended: off the storefront, unmarked too").isFalse();
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("unmarking the last variant of a published product takes its card off the list and search")
    void unmarkingTheLastVariantHidesTheCard() {
        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        projection.project(cup.productId());
        assertThat(listed()).containsExactly("LG-" + suffix + ".16");

        catalog.unpublishVariant(cup.productId(), extra);
        projection.project(cup.productId());
        assertThat(listed()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.catalog_entry WHERE product_id = ? AND published",
                Long.class, cup.productId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM product.products WHERE id = ?", String.class,
                cup.productId())).as("the product stays published").isEqualTo("PUBLISHED");

        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("a published product whose last variant image went away is hidden, not refused: no card stays listed")
    void lostImageHidesTheCard() {
        approve();
        catalog.publish(cup.productId());
        publishedImageOf(extra);
        catalog.publishVariant(cup.productId(), extra);
        projection.project(cup.productId());
        assertThat(listed()).containsExactly("LG-" + suffix + ".16");

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.media SET is_published = false WHERE variant_id = ?",
                extra));
        projection.project(cup.productId());
        assertThat(listed()).isEmpty();
        assertThat(projection.needsRepair(cup.productId())).as("hidden is settled, not retried").isFalse();

        catalog.unpublish(cup.productId());
        projection.project(cup.productId());
    }

    @Test
    @DisplayName("the new-design chooser: groups by product, only variants on the storefront with an active template")
    void designableProductsAreGrouped() {
        projection.project(jdbc.queryForObject("SELECT id FROM product.products WHERE code = 'LY-GIAY-DEMO'", UUID.class));
        var groups = storefront.designable("ly-giay-demo", null, 0, 20).items();
        assertThat(groups).singleElement().satisfies(group -> {
            assertThat(group.variants()).extracting(v -> v.sku()).containsExactly("LY-GIAY-DEMO-12OZ");
            assertThat(group.variants().getFirst().templateCode()).isNotBlank();
            assertThat(group.variants().getFirst().slug()).isEqualTo("ly-giay-demo-12oz");
        });
        assertThat(storefront.designable(null, groups.getFirst().productId(), 0, 20).items()).hasSize(1);
    }
}
