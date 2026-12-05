package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.TaxClass;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Formula;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of a product master row (table {@code product.products}). Not the domain model.
 *
 * <p>Two kinds of column, on purpose:</p>
 * <ul>
 *   <li>the master data the {@code Product} aggregate owns, read and written here;</li>
 *   <li>{@code categoryId}, {@code categoryName}, {@code brandName}: read-only. The primary category lives in
 *       {@code product.product_categories} and is
 *       written by the repository adapter; the brand and category names are read for display. The
 *       {@code @Formula}s are scalar subqueries, so the paginated list reads them without a join
 *       fetch or an N+1.</li>
 * </ul>
 *
 * <p>A product has no storefront slug or SEO of its own: the storefront shows its variants, each with its own
 * (kltn-docs 13 chốt lại 2026-12-02, Q2).</p>
 */
@Entity
@Table(name = "products", schema = "product")
public class ProductJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, length = 50, updatable = false)
    private String code;

    @Column(name = "name", nullable = false, length = 255)
    private String name;

    @Column(name = "brand_id")
    private UUID brandId;

    @Formula("(select b.name from product.brands b where b.id = brand_id)")
    private String brandName;

    @Formula("(select pc.category_id from product.product_categories pc where pc.product_id = id and pc.is_primary)")
    private UUID categoryId;

    /** The primary category's name, read like the brand's so a list row carries it without a lookup. */
    @Formula("(select c.name from product.product_categories pc join product.categories c on c.id = pc.category_id"
            + " where pc.product_id = id and pc.is_primary)")
    private String categoryName;

    @Column(name = "short_description", columnDefinition = "text")
    private String shortDescription;

    @Column(name = "description", columnDefinition = "text")
    private String description;


    @Enumerated(EnumType.STRING)
    @Column(name = "tax_class", length = 32)
    private TaxClass taxClass;

    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 16)
    private ProductKind kind;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ProductStatus status;

    /** Written by the aggregate since the lifecycle of 2026-12-04 (kltn-docs 01 §5.1): publishing is its move now. */
    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "discontinued_at")
    private Instant discontinuedAt;

    @Column(name = "discontinue_reason", length = 500)
    private String discontinueReason;

    @Column(name = "unpublished_at")
    private Instant unpublishedAt;

    @Column(name = "unpublish_reason", length = 500)
    private String unpublishReason;

    protected ProductJpaEntity() {
    }

    public ProductJpaEntity(UUID id, String code) {
        super(id);
        this.code = code;
    }

    public void setDetails(String name, UUID brandId, String shortDescription, String description,
                           TaxClass taxClass, ProductKind kind) {
        this.name = name;
        this.brandId = brandId;
        this.shortDescription = shortDescription;
        this.description = description;
        this.taxClass = taxClass;
        this.kind = kind;
    }

    public void setWorkflow(ProductStatus status, Instant publishedAt, Instant discontinuedAt,
                            String discontinueReason, Instant unpublishedAt, String unpublishReason) {
        this.status = status;
        this.publishedAt = publishedAt;
        this.discontinuedAt = discontinuedAt;
        this.discontinueReason = discontinueReason;
        this.unpublishedAt = unpublishedAt;
        this.unpublishReason = unpublishReason;
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public UUID getBrandId() { return brandId; }
    public String getBrandName() { return brandName; }
    public UUID getCategoryId() { return categoryId; }
    public String getCategoryName() { return categoryName; }
    public String getShortDescription() { return shortDescription; }
    public String getDescription() { return description; }
    public TaxClass getTaxClass() { return taxClass; }
    public ProductKind getKind() { return kind; }
    public ProductStatus getStatus() { return status; }
    public Instant getPublishedAt() { return publishedAt; }
    public Instant getDiscontinuedAt() { return discontinuedAt; }
    public String getDiscontinueReason() { return discontinueReason; }
    public Instant getUnpublishedAt() { return unpublishedAt; }
    public String getUnpublishReason() { return unpublishReason; }
}
