package com.stockflow.support;

import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.ProductPublication;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.product.internal.service.ProductTaxonomyService.CategoryDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Products as the product module itself makes them, for tests of what happens around a product's life
 * (SCRUM-461): created with a brand and a category, then published - the product, then its default variant, which
 * needs a published image of its own (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới). A catalogue variant has no
 * inventory item (V20270105000100).
 */
public final class ProductFixtures {

    private ProductFixtures() {
    }

    /** A new brand and a root category, for a product that can be published. */
    public record Taxonomy(UUID brandId, UUID categoryId) {
    }

    public static Taxonomy taxonomy(ProductTaxonomyService taxonomy, String suffix) {
        var brand = taxonomy.createBrand("BR-" + suffix, "Brand " + suffix, null);
        var category = taxonomy.createCategory("CAT-" + suffix, null,
                new CategoryDetails("Category " + suffix, 0, null, null, null, true));
        return new Taxonomy(brand.id(), category.id());
    }

    /** A DRAFT product with the given taxonomy; its code, and its default variant's SKU, is {@code FX-<suffix>}. */
    public static ProductSummary draft(ProductService products, Taxonomy taxonomy, String suffix) {
        return products.create(new CreateProductCommand("FX-" + suffix, "Fixture " + suffix,
                taxonomy.brandId(), taxonomy.categoryId(), null, null, TaxClass.STANDARD, null));
    }

    /**
     * PUBLISHED, its default variant PUBLISHED: what a quote or an order may take. The variant's own image is written
     * as the upload flow leaves it (a published row of {@code product.media}), as {@code VariantPublicationIntegrationTest}
     * does; the moves themselves go through {@link ProductPublication}.
     */
    public static ProductSummary published(ProductService products, ProductPublication publication, JdbcTemplate jdbc,
                                           TransactionTemplate tx, Taxonomy taxonomy, String suffix, UUID poster) {
        ProductSummary created = draft(products, taxonomy, suffix);
        publication.publish(created.productId());
        UUID variantId = defaultVariantOf(jdbc, created.productId());
        publishedImageOf(jdbc, tx, variantId, poster);
        publication.publishVariant(created.productId(), variantId);
        return products.findById(created.productId()).orElseThrow();
    }

    /** The product's default variant. */
    public static UUID defaultVariantOf(JdbcTemplate jdbc, UUID productId) {
        return jdbc.queryForObject("SELECT id FROM product.variants WHERE product_id = ? AND is_default", UUID.class,
                productId);
    }

    /**
     * A published image of the variant's own, as the upload flow leaves it (in a transaction: no autocommit);
     * {@code poster} is a real user, who posted it.
     */
    public static void publishedImageOf(JdbcTemplate jdbc, TransactionTemplate tx, UUID variantId, UUID poster) {
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.media (id, variant_id, kind, url, is_published, "
                + "published_at, published_by, created_by) VALUES (?, ?, 'IMAGE', 'https://cdn.example.test/x.png', "
                + "true, now(), ?, 'fixture')", UUID.randomUUID(), variantId, poster));
    }
}
