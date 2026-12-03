package com.stockflow.product.internal.service;

import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.api.PageResponse;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.domain.VariantStatus;
import com.stockflow.product.internal.entity.ProductJpaEntity;
import com.stockflow.product.internal.entity.VariantJpaEntity;
import com.stockflow.product.internal.repository.ProductSearchRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The catalogue variants of every product, for the back-office variant list (plan 2026-12-02 §5.2.1): one query
 * for a page of variants, one for the products they belong to. A filter on the product (category, brand, kind, its
 * name or code in the search text) is a subquery on {@code product.products}; there is no JPA association to join.
 *
 * <p>Options are not listed: a variant's name already reads them out ("Ly giấy · 12oz · Trắng"), and resolving
 * them per product's axes would cost a query per product on the page. The detail screen shows them.</p>
 */
@Service
@Transactional(readOnly = true)
public class VariantListingService {

    private static final SortWhitelist SORT = SortWhitelist.of("sku", "name", "status", "createdAt", "lastModifiedAt")
            .withDefault("lastModifiedAt", Sort.Direction.DESC);

    private final VariantJpaRepository variants;
    private final ProductSearchRepository products;

    public VariantListingService(VariantJpaRepository variants, ProductSearchRepository products) {
        this.variants = variants;
        this.products = products;
    }

    /** Every field optional; {@code search} matches the SKU, the variant's name and the product's name or code. */
    public record VariantSearch(String search, String sku, UUID productId, List<VariantStatus> statuses,
                                UUID categoryId, UUID brandId, ProductKind kind) {
    }

    /** One row: the variant with the product it belongs to (null only if the product row vanished meanwhile). */
    public record VariantRow(UUID variantId, UUID productId, String sku, String name, VariantStatus status,
                             boolean defaultVariant, Instant createdAt, Instant lastModifiedAt,
                             ProductSummary product) {
    }

    public PageResponse<VariantRow> list(VariantSearch criteria, int page, int size, String sort) {
        var pageable = Pages.of(page, size, SORT.parse(sort));
        var found = variants.findAll(specOf(criteria), pageable);
        Map<UUID, ProductSummary> owners = found.isEmpty() ? Map.of()
                : products.summaries(found.map(VariantJpaEntity::getProductId).toSet()).stream()
                        .collect(Collectors.toMap(ProductSummary::productId, Function.identity()));
        return Pages.toResponse(found.map(v -> new VariantRow(v.getId(), v.getProductId(), v.getSku(), v.getName(), v.getStatus(),
                v.isDefaultVariant(), v.getCreatedAt(), v.getLastModifiedAt(), owners.get(v.getProductId()))));
    }

    /**
     * One variant as a list row, by its id alone - the back-office opens a variant's page from the variant list
     * without its product's id; empty when there is no such variant.
     */
    public Optional<VariantRow> find(UUID variantId) {
        return variants.findById(variantId).map(v -> new VariantRow(v.getId(), v.getProductId(), v.getSku(),
                v.getName(), v.getStatus(), v.isDefaultVariant(), v.getCreatedAt(), v.getLastModifiedAt(),
                products.summaries(Set.of(v.getProductId())).stream().findFirst().orElse(null)));
    }

    static Specification<VariantJpaEntity> specOf(VariantSearch c) {
        Specification<VariantJpaEntity> text = c.search() == null || c.search().isBlank() ? Specs.all()
                : Specs.<VariantJpaEntity>contains("sku", c.search())
                        .or(Specs.contains("name", c.search()))
                        .or(productWhere(Specs.<ProductJpaEntity>contains("name", c.search())
                                .or(Specs.contains("code", c.search()))));
        Specification<VariantJpaEntity> spec = text
                .and(Specs.contains("sku", c.sku()))
                .and(Specs.eq("productId", c.productId()))
                .and(Specs.in("status", c.statuses()));
        if (c.categoryId() != null || c.brandId() != null || c.kind() != null) {
            spec = spec.and(productWhere(Specification.<ProductJpaEntity>where(Specs.eq("categoryId", c.categoryId()))
                    .and(Specs.eq("brandId", c.brandId()))
                    .and(Specs.eq("kind", c.kind()))));
        }
        return spec;
    }

    /** {@code productId IN (select id from product.products where ...)}. */
    private static Specification<VariantJpaEntity> productWhere(Specification<ProductJpaEntity> productSpec) {
        return (root, query, cb) -> {
            Subquery<UUID> sub = query.subquery(UUID.class);
            Root<ProductJpaEntity> product = sub.from(ProductJpaEntity.class);
            sub.select(product.get("id")).where(productSpec.toPredicate(product, query, cb));
            return root.get("productId").in(sub);
        };
    }
}
