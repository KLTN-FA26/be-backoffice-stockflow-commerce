package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Specs;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.domain.Product;
import com.stockflow.product.internal.domain.ProductId;
import com.stockflow.product.internal.domain.ProductRepository;
import com.stockflow.product.internal.domain.ProductTaxClass;
import com.stockflow.product.internal.domain.ReferenceStatus;
import com.stockflow.product.internal.entity.ProductJpaEntity;
import jakarta.persistence.EntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Adapter: implements both the aggregate's domain port and the read-side search interface on top
 * of Spring Data. One class, two interfaces — see {@link ProductSearchRepository}'s javadoc for why
 * listing isn't part of {@link ProductRepository}.
 */
@Repository
class ProductRepositoryAdapter implements ProductRepository, ProductSearchRepository {

    private final ProductJpaRepository jpa;
    private final CategoryJpaRepository categories;
    private final BrandJpaRepository brands;
    private final VariantJpaRepository variants;
    private final CustomerSkuJpaRepository customerSkus;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    ProductRepositoryAdapter(ProductJpaRepository jpa, CategoryJpaRepository categories, BrandJpaRepository brands,
                             VariantJpaRepository variants, CustomerSkuJpaRepository customerSkus, JdbcTemplate jdbc,
                             EntityManager entityManager) {
        this.customerSkus = customerSkus;
        this.jpa = jpa;
        this.categories = categories;
        this.brands = brands;
        this.variants = variants;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<Product> findById(ProductId id) {
        return jpa.findById(id.value()).map(ProductPersistenceMapper::toDomain);
    }

    @Override
    public Optional<Product> findForUpdate(ProductId id) {
        return jpa.lockById(id.value()).map(ProductPersistenceMapper::toDomain);
    }

    @Override
    public boolean containsSku(UUID productId, String sku) {
        // A design is made for a customer's SKU of the product as much as for one of its variants.
        return jpa.containsSku(productId, sku) || jpa.containsCustomerSku(productId, sku);
    }

    @Override
    public Optional<String> nameForSku(String sku) {
        var names = new java.util.ArrayList<>(jpa.namesForSku(sku));
        names.addAll(jpa.namesForCustomerSku(sku));
        return names.size() == 1 ? Optional.of(names.getFirst()) : Optional.empty();
    }

    @Override
    public java.util.Map<String, com.stockflow.product.api.TaxClass> taxClassesOf(java.util.Collection<String> skus) {
        java.util.Map<String, com.stockflow.product.api.TaxClass> classes = new java.util.HashMap<>();
        if (skus == null || skus.isEmpty()) {
            return classes;
        }
        for (Object[] row : jpa.taxClassesOf(skus)) {
            classes.put((String) row[0], (com.stockflow.product.api.TaxClass) row[1]);
        }
        for (Object[] row : jpa.customerSkuTaxClassesOf(skus)) {
            classes.put((String) row[0], (com.stockflow.product.api.TaxClass) row[1]);
        }
        return classes;
    }

    @Override
    public List<ProductTaxClass> taxClassesBySku(java.util.Collection<String> skus) {
        if (skus == null || skus.isEmpty()) {
            return List.of();
        }
        List<Object[]> rows = new java.util.ArrayList<>(jpa.taxClassesBySku(skus));
        rows.addAll(jpa.customerSkuTaxClassesBySku(skus));
        rows.sort(java.util.Comparator.comparing(row -> (String) row[0]));
        return rows.stream().map(row -> new ProductTaxClass((String) row[0], (UUID) row[1],
                (String) row[2], (String) row[3], (ProductStatus) row[4],
                (com.stockflow.product.api.TaxClass) row[5], ((Number) row[6]).longValue())).toList();
    }

    @Override
    public Optional<ProductTaxClass> taxClassOf(ProductId id) {
        return jpa.taxClassOf(id.value()).stream().findFirst().map(row -> new ProductTaxClass(null, (UUID) row[0],
                (String) row[1], (String) row[2], (ProductStatus) row[3],
                (com.stockflow.product.api.TaxClass) row[4], ((Number) row[5]).longValue()));
    }

    @Override
    public java.util.Map<String, String> variantSlugsOf(java.util.Collection<String> skus) {
        if (skus.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<String, String> slugs = new java.util.HashMap<>();
        jdbc.query("select sku, slug from product.variants where sku in ("
                        + String.join(",", java.util.Collections.nCopies(skus.size(), "?")) + ")",
                (java.sql.ResultSet r) -> { slugs.put(r.getString(1), r.getString(2)); }, skus.toArray());
        return slugs;
    }

    @Override
    public java.util.Map<String, String> variantNamesOf(java.util.Collection<String> skus) {
        java.util.Map<String, String> names = new java.util.HashMap<>();
        if (skus == null || skus.isEmpty()) {
            return names;
        }
        for (Object[] row : jpa.variantNamesOf(skus)) {
            names.put((String) row[0], (String) row[1]);
        }
        for (Object[] row : jpa.customerSkuNamesOf(skus)) {
            names.put((String) row[0], (String) row[1]);
        }
        return names;
    }

    @Override
    public boolean existsByCode(String code) {
        return jpa.existsByCode(code);
    }

    @Override
    public boolean skuExists(String sku) {
        // A code names one thing: a variant's or a customer's own SKU's (tg_variants_code_free).
        return variants.existsBySku(sku) || customerSkus.existsBySku(sku);
    }

    @Override
    public boolean existsById(ProductId id) {
        return jpa.existsById(id.value());
    }

    @Override
    public ReferenceStatus categoryStatus(UUID categoryId) {
        return categories.findById(categoryId)
                .map(c -> c.isActive() ? ReferenceStatus.ACTIVE : ReferenceStatus.INACTIVE)
                .orElse(ReferenceStatus.MISSING);
    }

    @Override
    public ReferenceStatus brandStatus(UUID brandId) {
        return brands.findById(brandId)
                .map(b -> b.isActive() ? ReferenceStatus.ACTIVE : ReferenceStatus.INACTIVE)
                .orElse(ReferenceStatus.MISSING);
    }

    @Override
    public List<String> skusOf(ProductId id) {
        // Its variants' and its customers' own SKUs (V20270105000100): quotes and orders name the latter, so what
        // still refers to a product being discontinued or deleted is found through them.
        List<String> skus = new java.util.ArrayList<>(variants.findByProductIdOrderByPositionAscIdAsc(id.value())
                .stream().map(com.stockflow.product.internal.entity.VariantJpaEntity::getSku).toList());
        customerSkus.findByProductIdOrderBySkuAscIdAsc(id.value()).forEach(c -> skus.add(c.getSku()));
        return skus;
    }

    /**
     * Variants first (their foreign key to the product is RESTRICT), flushed one statement at a time so a
     * foreign key that still holds — an order line, a cart line, a design, a storefront listing or price
     * — is answered here as {@code PRODUCT_IN_USE}, not at commit as a 500.
     */
    @Override
    public void delete(ProductId id) {
        try {
            variants.deleteAll(variants.findByProductIdOrderByPositionAscIdAsc(id.value()));
            variants.flush();
            jpa.deleteById(id.value());
            jpa.flush();
        } catch (DataIntegrityViolationException stillReferenced) {
            throw new BusinessException(ErrorCode.PRODUCT_IN_USE,
                    "Product %s is still referenced and cannot be deleted".formatted(id), stillReferenced);
        }
    }

    /**
     * Insert or update, then the primary category, then a refresh.
     *
     * <p>The flush comes first because the category row references the product. The refresh comes
     * last because the entity's brand name and primary category are subqueries and its audit
     * columns are set at flush time: without it, the summary read right after a write would show
     * what was there before it.</p>
     */
    @Override
    public Product save(Product product) {
        UUID id = product.id().value();
        ProductJpaEntity entity = jpa.findById(id)
                .orElseGet(() -> new ProductJpaEntity(id, product.code(), slugFor(product.code(), id)));
        ProductPersistenceMapper.applyToEntity(product, entity);
        entity = jpa.saveAndFlush(entity);
        writePrimaryCategory(id, product.categoryId());
        entityManager.refresh(entity);
        return ProductPersistenceMapper.toDomain(entity);
    }

    @Override
    public Page<ProductSummary> search(ProductSearchCriteria criteria, Pageable pageable) {
        Specification<ProductJpaEntity> spec = Specification
                .<ProductJpaEntity>where(Specs.<ProductJpaEntity>contains("name", criteria.search())
                        .or(Specs.contains("code", criteria.search())))
                .and(Specs.in("status", criteria.statuses()))
                .and(Specs.eq("categoryId", criteria.categoryId()))
                .and(Specs.eq("brandId", criteria.brandId()));
        return jpa.findAll(spec, pageable).map(ProductPersistenceMapper::toSummary);
    }

    @Override
    public Optional<ProductSummary> summary(UUID productId) {
        return jpa.findById(productId).map(ProductPersistenceMapper::toSummary);
    }

    /** Both ids are checked: {@link Specs#eq} with a null value matches every row, the whole catalogue here. */
    @Override
    public List<ProductSummary> sameBrandAndCategory(UUID brandId, UUID categoryId) {
        Specification<ProductJpaEntity> spec = Specification.allOf(List.of(
                Specs.eq("brandId", Objects.requireNonNull(brandId, "brandId")),
                Specs.eq("categoryId", Objects.requireNonNull(categoryId, "categoryId")),
                Specs.notEq("status", ProductStatus.DISCONTINUED)));
        return jpa.findAll(spec).stream().map(ProductPersistenceMapper::toSummary).toList();
    }

    @Override
    public List<ProductSummary> summaries(java.util.Collection<UUID> productIds) {
        if (productIds.isEmpty()) {
            return List.of();
        }
        return jpa.findAllById(productIds).stream().map(ProductPersistenceMapper::toSummary).toList();
    }

    /** The one primary category ({@code uk_product_categories_primary}); secondary ones are kept. */
    private void writePrimaryCategory(UUID productId, UUID categoryId) {
        jdbc.update("""
                delete from product.product_categories
                 where product_id = ? and is_primary and category_id is distinct from ?
                """, productId, categoryId);
        if (categoryId != null) {
            jdbc.update("""
                    insert into product.product_categories (id, product_id, category_id, is_primary, created_at)
                    values (?, ?, ?, true, now())
                    on conflict (product_id, category_id) do update set is_primary = true, last_modified_at = now()
                    """, com.stockflow.common.id.Identifiers.newId(), productId, categoryId);
        }
    }

    /** The storefront slug: the code in lower case, made unique with the id when another product has it. */
    private String slugFor(String code, UUID id) {
        String slug = Slugs.of(code);
        return jpa.existsBySlug(slug) ? slug + "-" + id.toString().replace("-", "").substring(24) : slug;
    }
}
