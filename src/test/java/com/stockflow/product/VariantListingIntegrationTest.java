package com.stockflow.product;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.domain.VariantStatus;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.product.internal.service.ProductTaxonomyService.CategoryDetails;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.product.internal.service.ProductVariantService.NewVariant;
import com.stockflow.product.internal.service.VariantListingService;
import com.stockflow.product.internal.service.VariantListingService.VariantRow;
import com.stockflow.product.internal.service.VariantListingService.VariantSearch;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/v1/variants} behind its service (plan 2026-12-02 §5.2.1): the variants of every product, each
 * with what a list shows of its product, filtered on the variant and on the product. Every case narrows to this
 * test's own brand, so rows other tests leave in the shared database do not count.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class VariantListingIntegrationTest {

    @Autowired ProductService products;
    @Autowired com.stockflow.product.api.ProductPublication publication;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired ProductVariantService variants;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired VariantListingService listing;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean CurrentUserProvider users;

    String suffix;
    UUID brand;
    UUID cups;
    UUID boxes;
    ProductSummary paperCup;
    ProductSummary box;

    @BeforeEach
    void catalogue() {
        UUID editor = tx.execute(s -> ReferenceRows.user(entityManager));
        when(users.current()).thenReturn(Optional.of(new CurrentUser(editor, "test-" + editor, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        brand = taxonomy.createBrand("BR-" + suffix, "Brand " + suffix, null).id();
        cups = taxonomy.createCategory("CUP-" + suffix, null, new CategoryDetails("Ly", 0, null, null, null, true)).id();
        boxes = taxonomy.createCategory("BOX-" + suffix, null, new CategoryDetails("Hộp", 0, null, null, null, true)).id();
        paperCup = products.create(new CreateProductCommand("LG-" + suffix, "Ly giấy " + suffix, brand, cups,
                "Ly in logo", null, TaxClass.STANDARD, List.of()));
        variants.add(paperCup.productId(), new NewVariant("LG-" + suffix + "-16", "Ly giấy 16oz", null, null));
        box = products.create(new CreateProductCommand("HG-" + suffix, "Hộp giấy " + suffix, brand, boxes,
                "Hộp in logo", null, TaxClass.STANDARD, List.of()));
    }

    private List<VariantRow> list(VariantSearch search) {
        return listing.list(search, 0, 50, "sku").items();
    }

    private VariantSearch ofBrand() {
        return new VariantSearch(null, null, null, null, null, brand, null);
    }

    @Test
    @DisplayName("lists the variants of every product, each row with its product's code, name, brand and category")
    void listsAcrossProducts() {
        var rows = list(ofBrand());
        assertThat(rows).extracting(VariantRow::sku)
                .containsExactly("HG-" + suffix, "LG-" + suffix, "LG-" + suffix + "-16");
        VariantRow extra = rows.get(2);
        assertThat(extra.productId()).isEqualTo(paperCup.productId());
        assertThat(extra.product().code()).isEqualTo("LG-" + suffix);
        assertThat(extra.product().name()).isEqualTo("Ly giấy " + suffix);
        assertThat(extra.product().brandName()).isEqualTo("Brand " + suffix);
        assertThat(extra.product().categoryName()).isEqualTo("Ly");
        assertThat(extra.status()).isEqualTo(VariantStatus.DRAFT);
    }

    @Test
    @DisplayName("q matches the SKU, the variant's name and the product's name or code, ignoring case")
    void searchText() {
        assertThat(list(new VariantSearch("lg-" + suffix.toLowerCase() + "-16", null, null, null, null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("LG-" + suffix + "-16");
        assertThat(list(new VariantSearch("16OZ", null, null, null, null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("LG-" + suffix + "-16");
        assertThat(list(new VariantSearch("hộp giấy", null, null, null, null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("HG-" + suffix);
        assertThat(list(new VariantSearch("hg-" + suffix, null, null, null, null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("HG-" + suffix);
    }

    @Test
    @DisplayName("filters by SKU, product, status and category")
    void filters() {
        assertThat(list(new VariantSearch(null, "-16", null, null, null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("LG-" + suffix + "-16");
        assertThat(list(new VariantSearch(null, null, box.productId(), null, null, null, null)))
                .extracting(VariantRow::sku).containsExactly("HG-" + suffix);
        assertThat(list(new VariantSearch(null, null, null, null, cups, brand, null)))
                .extracting(VariantRow::sku).containsExactly("LG-" + suffix, "LG-" + suffix + "-16");

        // The box published and its variant with it (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới); the
        // variant is published directly, its image beside the point here.
        publication.publish(box.productId());
        tx.executeWithoutResult(s -> jdbc.update("update product.variants set status = 'PUBLISHED', "
                + "published_at = now(), published_by = 'qa' where product_id = ?", box.productId()));
        assertThat(list(new VariantSearch(null, null, null, List.of(VariantStatus.PUBLISHED), null, brand, null)))
                .extracting(VariantRow::sku).containsExactly("HG-" + suffix);
        assertThat(list(new VariantSearch(null, null, null, List.of(), null, brand, null))).isEmpty();
    }

    @Test
    @DisplayName("pages and sorts on the variant: a page smaller than the result says how many there are")
    void pages() {
        var page = listing.list(ofBrand(), 0, 2, "sku,desc");
        assertThat(page.items()).extracting(VariantRow::sku).containsExactly("LG-" + suffix + "-16", "LG-" + suffix);
        assertThat(page.totalElements()).isEqualTo(3);
    }

    @Test
    @DisplayName("finds one variant by its id alone, with its product; nothing for an unknown id")
    void findsOneById() {
        VariantRow extra = list(ofBrand()).get(2);
        var found = listing.find(extra.variantId());
        assertThat(found).isPresent();
        assertThat(found.get().productId()).isEqualTo(paperCup.productId());
        assertThat(found.get().sku()).isEqualTo("LG-" + suffix + "-16");
        assertThat(found.get().product().name()).isEqualTo("Ly giấy " + suffix);
        assertThat(listing.find(UUID.randomUUID())).isEmpty();
    }
}
